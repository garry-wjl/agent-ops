package ink.garry.rd.agent.ws.application.sandbox;

import cn.hutool.core.util.StrUtil;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDetailDTO;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 会话沙箱领取：按会话绑定实例，复用存活实例，规格取自 Agent 绑定的沙箱。
 * <p>
 * 从 {@link ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeAgentEngine} 中抽出的
 * 通用能力，供 ACP 通道复用，行为与现网保持一致（同样的池/规格/降级顺序）。
 * <p>
 * 键前缀由调用方给出：HTTP 通道沿用 {@code opencode:sandbox:}，ACP 通道使用
 * {@code acp:sandbox:}；按设计不做键迁移，两条通路的绑定互不读取。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SessionSandboxProvisioner {

    /** 模板默认规格（0.5C / 1Gi），与沙箱模板保持一致 */
    private static final BigDecimal DEFAULT_CPU = new BigDecimal("0.5");
    private static final int DEFAULT_MEMORY_MB = 1024;

    private final RedissonClient redissonClient;
    private final SandboxContainerGateway sandboxContainerGateway;
    private final SandboxProperties sandboxProperties;
    private final SandboxPoolService poolService;
    private final ink.garry.rd.agent.ws.application.sandbox.SandboxQueryService sandboxQueryService;

    /**
     * 领取或复用会话沙箱。
     *
     * @param keyPrefix  绑定键前缀
     * @param sessionNum 会话编号
     * @param snapshot   配置快照，用于解析绑定的沙箱规格
     * @param env        创建时的环境变量
     * @param template   沙箱模板名
     * @param phase      打点回调，可空
     * @return 实例编号
     */
    public String ensure(String keyPrefix, String sessionNum, AgentDTO.ConfigSnapshot snapshot,
                         Map<String, String> env, String template, Consumer<String> phase) {
        // 预热与首问可能并发领取：加锁避免同一会话起两个沙箱、两个桥
        org.redisson.api.RLock lock = redissonClient.getLock(keyPrefix + "prepare-lock:" + sessionNum);
        acquireLockOrThrow(lock);
        try {
            return ensureLocked(keyPrefix, sessionNum, snapshot, env, template, phase);
        } finally {
            unlockQuietly(lock);
        }
    }

    /**
     * 强制换绑会话沙箱：旧实例已失效时调用。
     * <p>
     * 锁内先检查 Redis 绑定，若已被并发换绑到其他存活实例则直接复用；仍指向旧实例时清理旧实例并新建绑定。
     *
     * @param keyPrefix       绑定键前缀
     * @param sessionNum      会话编号
     * @param snapshot        配置快照
     * @param env             创建时的环境变量
     * @param template        沙箱模板名
     * @param staleInstanceId 已失效的实例编号
     * @param phase           打点回调，可空
     * @return 新的可用实例编号
     */
    public String rebind(String keyPrefix, String sessionNum, AgentDTO.ConfigSnapshot snapshot,
                         Map<String, String> env, String template, String staleInstanceId,
                         Consumer<String> phase) {
        org.redisson.api.RLock lock = redissonClient.getLock(keyPrefix + "prepare-lock:" + sessionNum);
        acquireLockOrThrow(lock);
        try {
            RBucket<String> bucket = redissonClient.getBucket(keyPrefix + sessionNum);
            String existing = bucket.get();
            if (existing != null && !existing.equals(staleInstanceId)
                    && sandboxContainerGateway.isAlive(existing)) {
                report(phase, "sandbox_reused id=" + existing);
                return existing;
            }
            if (existing != null && existing.equals(staleInstanceId)) {
                safeKill(existing);
                try {
                    bucket.delete();
                } catch (Exception ex) {
                    log.warn("[sandbox] delete stale binding failed key={}: {}",
                            keyPrefix + sessionNum, ex.getMessage());
                }
            }
            report(phase, "sandbox_rebind staleId=" + staleInstanceId);
            return createAndBind(bucket, snapshot, env, template, phase);
        } finally {
            unlockQuietly(lock);
        }
    }

    /**
     * 探测沙箱实例是否存活。
     *
     * @param instanceId 实例编号
     * @return 是否存活
     */
    public boolean isAlive(String instanceId) {
        if (StrUtil.isBlank(instanceId)) {
            return false;
        }
        try {
            return sandboxContainerGateway.isAlive(instanceId);
        } catch (Exception ex) {
            log.warn("[sandbox] probe alive failed instanceId={}: {}", instanceId, ex.getMessage());
            return false;
        }
    }

    private void acquireLockOrThrow(org.redisson.api.RLock lock) {
        boolean locked = false;
        try {
            locked = lock.tryLock(5, 60, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "会话沙箱准备繁忙，请重试");
        }
    }

    private void unlockQuietly(org.redisson.api.RLock lock) {
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception ex) {
            log.warn("[sandbox] unlock prepare lock failed: {}", ex.getMessage());
        }
    }

    private void safeKill(String instanceId) {
        try {
            sandboxContainerGateway.kill(instanceId);
        } catch (Exception ex) {
            log.warn("[sandbox] kill stale instance failed instanceId={}: {}",
                    instanceId, ex.getMessage());
        }
    }

    private String ensureLocked(String keyPrefix, String sessionNum, AgentDTO.ConfigSnapshot snapshot,
                                Map<String, String> env, String template, Consumer<String> phase) {
        RBucket<String> bucket = redissonClient.getBucket(keyPrefix + sessionNum);
        String existing = bucket.get();
        if (existing != null && sandboxContainerGateway.isAlive(existing)) {
            report(phase, "sandbox_reused id=" + existing);
            return existing;
        }
        return createAndBind(bucket, snapshot, env, template, phase);
    }

    private String createAndBind(RBucket<String> bucket, AgentDTO.ConfigSnapshot snapshot,
                                 Map<String, String> env, String template, Consumer<String> phase) {
        TargetSpec target = resolveTargetSpec(snapshot);
        String chosenTemplate = target != null && StrUtil.isNotBlank(target.template())
                ? target.template() : template;
        try {
            long started = System.currentTimeMillis();
            String created = sandboxContainerGateway.createWithTemplate(
                    target == null ? null : target.cpu(),
                    target == null ? 0 : target.memoryMb(),
                    (int) sandboxProperties.getTtlMinutes(),
                    null, env, chosenTemplate);
            bucket.set(created, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            report(phase, "sandbox_created id=" + created
                    + " costMs=" + (System.currentTimeMillis() - started));
            return created;
        } catch (RuntimeException ex) {
            if (target != null && StrUtil.isBlank(target.template())) {
                // 仅旧规格（非三档模板）创建失败时降级；规格模板失败必须显式报错，避免跑错规格
                log.warn("[sandbox] create with spec failed, fallback default: {}", ex.getMessage());
                return createDefault(bucket, env, template, phase);
            }
            log.warn("[sandbox] create with template failed template={}: {}", chosenTemplate, ex.getMessage());
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "会话工作目录不可用");
        }
    }

    private String createDefault(RBucket<String> bucket, Map<String, String> env, String template,
                                 Consumer<String> phase) {
        try {
            String created = sandboxContainerGateway.createWithTemplate(
                    null, 0, (int) sandboxProperties.getTtlMinutes(), null, env, template);
            bucket.set(created, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            report(phase, "sandbox_created_default id=" + created);
            return created;
        } catch (RuntimeException ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "会话工作目录不可用");
        }
    }

    /**
     * 读取 Agent 绑定沙箱资产上的静态环境变量（管理页「沙箱环境变量」）。
     * <p>
     * 供创建容器与每轮 {@code .agentops-env.turn*} 合并；未绑定或读取失败返回空表。
     *
     * @param snapshot Agent 配置快照（可空）
     * @return 可变副本；可能为空
     */
    public Map<String, String> resolveSandboxEnv(AgentDTO.ConfigSnapshot snapshot) {
        if (snapshot == null || StrUtil.isBlank(snapshot.getSandboxRef())) {
            return new LinkedHashMap<>();
        }
        try {
            SandboxDetailDTO detail = sandboxQueryService.getDetail(snapshot.getSandboxRef());
            if (detail == null || detail.getSandbox() == null || detail.getSandbox().getEnv() == null) {
                return new LinkedHashMap<>();
            }
            return new LinkedHashMap<>(detail.getSandbox().getEnv());
        } catch (Exception ex) {
            log.warn("[sandbox] resolve sandbox env failed ref={}: {}",
                    snapshot.getSandboxRef(), ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    /**
     * 把沙箱静态 env 垫到底层，再叠加上层（请求头映射等可覆盖同名键）。
     *
     * @param snapshot Agent 配置快照（可空）
     * @param overlay  上层 env（可空）
     * @return 合并后的新 map
     */
    public Map<String, String> mergeWithSandboxEnv(AgentDTO.ConfigSnapshot snapshot,
                                                     Map<String, String> overlay) {
        Map<String, String> merged = resolveSandboxEnv(snapshot);
        if (overlay != null && !overlay.isEmpty()) {
            merged.putAll(overlay);
        }
        return merged;
    }

    /**
     * 解析 Agent 绑定沙箱的规格；未绑定或等于模板默认规格时返回 {@code null}。
     */
    private TargetSpec resolveTargetSpec(AgentDTO.ConfigSnapshot snapshot) {
        if (snapshot == null || StrUtil.isBlank(snapshot.getSandboxRef())) {
            return null;
        }
        try {
            SandboxDetailDTO detail = sandboxQueryService.getDetail(snapshot.getSandboxRef());
            if (detail == null || detail.getSandbox() == null) {
                return null;
            }
            BigDecimal cpu = detail.getSandbox().getCpu();
            Integer memoryMb = detail.getSandbox().getMemoryMb();
            if (cpu == null || memoryMb == null || memoryMb <= 0) {
                return null;
            }
            if (cpu.compareTo(DEFAULT_CPU) == 0 && memoryMb == DEFAULT_MEMORY_MB) {
                return null;
            }
            return new TargetSpec(cpu, memoryMb,
                    sandboxProperties.resolveSandboxTemplate(cpu, memoryMb, null));
        } catch (Exception ex) {
            log.warn("[sandbox] resolve target spec failed ref={}: {}",
                    snapshot.getSandboxRef(), ex.getMessage());
            return null;
        }
    }

    private static void report(Consumer<String> phase, String message) {
        if (phase != null) {
            phase.accept(message);
        }
    }

    /** 目标规格：CPU 核数 / 内存 MB / 规格模板（旧规格为空，走调用方默认模板）。 */
    private record TargetSpec(BigDecimal cpu, int memoryMb, String template) {
    }
}
