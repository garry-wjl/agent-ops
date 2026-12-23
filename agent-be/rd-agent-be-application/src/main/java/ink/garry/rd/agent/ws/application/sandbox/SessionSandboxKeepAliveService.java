package ink.garry.rd.agent.ws.application.sandbox;

import cn.hutool.core.util.StrUtil;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.Disposables;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

/**
 * 长任务期间为会话沙箱续期。
 * <p>
 * ACP / OpenCode 通道的容器创建时只有 {@code ttlMinutes}（默认 10 分钟）的存活窗口，
 * exec 本身不会续期；超过窗口容器会被运行时回收，表现为 turn 流中断。
 * 本服务在跑轮期间按固定间隔 renew 容器并滑动 Redis 绑定 TTL。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionSandboxKeepAliveService {

    private final SandboxContainerGateway sandboxContainerGateway;
    private final SandboxProperties sandboxProperties;
    private final RedissonClient redissonClient;

    /**
     * 启动续期心跳。
     *
     * @param bindKey    Redis 会话→实例绑定 key（可空）
     * @param instanceId 沙箱实例编号
     * @return 可释放句柄；实例为空时返回空句柄
     */
    public Disposable start(String bindKey, String instanceId) {
        if (StrUtil.isBlank(instanceId)) {
            return Disposables.disposed();
        }
        Duration interval = Duration.ofSeconds(Math.max(1, sandboxProperties.getKeepAliveIntervalSeconds()));
        // 立即续期一次，避免容器恰好在轮次开始时到期；renew 是阻塞 HTTP，不能占 parallel
        return Flux.interval(Duration.ZERO, interval, Schedulers.boundedElastic())
                .subscribe(tick -> renewOnce(bindKey, instanceId),
                        err -> log.warn("[sandbox-keepalive] stop instanceId={} err={}",
                                instanceId, err.toString()));
    }

    /**
     * 续期一次：容器到期时间后移，并滑动 Redis 绑定 TTL。
     *
     * @param bindKey    Redis 绑定 key（可空）
     * @param instanceId 沙箱实例编号
     */
    void renewOnce(String bindKey, String instanceId) {
        try {
            sandboxContainerGateway.renew(instanceId, Math.max(1, sandboxProperties.getRenewalMinutes()));
        } catch (Exception ex) {
            log.warn("[sandbox-keepalive] renew failed instanceId={}: {}", instanceId, ex.getMessage());
            if (StrUtil.isNotBlank(bindKey)) {
                invalidateBindingIfDead(bindKey, instanceId);
            }
            return;
        }
        if (StrUtil.isBlank(bindKey)) {
            return;
        }
        try {
            Duration bindTtl = Duration.ofMinutes(Math.max(1L, sandboxProperties.getTtlMinutes()));
            redissonClient.getBucket(bindKey).expire(bindTtl);
        } catch (Exception ex) {
            log.warn("[sandbox-keepalive] refresh bind ttl failed key={}: {}", bindKey, ex.getMessage());
        }
    }

    private void invalidateBindingIfDead(String bindKey, String instanceId) {
        try {
            if (sandboxContainerGateway.isAlive(instanceId)) {
                return;
            }
            redissonClient.getBucket(bindKey).delete();
            log.warn("[sandbox-keepalive] dead instance binding invalidated key={} instanceId={}",
                    bindKey, instanceId);
        } catch (Exception ex) {
            log.warn("[sandbox-keepalive] probe alive failed key={} instanceId={}: {}",
                    bindKey, instanceId, ex.getMessage());
        }
    }
}