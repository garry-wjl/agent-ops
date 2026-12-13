package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.StrUtil;
import ink.garry.rd.agent.ws.application.session.SessionCommandService;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.session.dto.SessionDTO;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;

/**
 * AG-UI threadId ↔ 平台 sessionNum 映射。
 * <p>
 * 客户端可传任意 threadId：首次出现时新建平台会话并缓存映射；
 * 若 threadId 本身是平台会话号（SES...），直接复用。续传时要求映射已存在。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgUiThreadService {

    /** threadId 映射前缀 */
    private static final String KEY_PREFIX = "agui:thread:";

    /** 映射保留时长：跨天继续对话仍可复用 */
    private static final Duration TTL = Duration.ofDays(7);

    private final RedissonClient redissonClient;
    private final SessionCommandService sessionCommandService;

    /**
     * 解析会话。
     *
     * @param agentNum       目标 Agent（校验会话归属）
     * @param threadId       客户端线程标识，可空
     * @param operatorId     操作人
     * @param context        会话默认上下文
     * @param createIfMissing 未命中时是否允许新建会话（续传传 false）
     * @return 平台会话号
     */
    public String resolveSession(String agentNum, String threadId, String operatorId,
                                 Map<String, Object> context, boolean createIfMissing) {
        String direct = existingSession(agentNum, threadId);
        if (direct != null) {
            return direct;
        }
        if (StrUtil.isNotBlank(threadId)) {
            RBucket<String> bucket = redissonClient.getBucket(KEY_PREFIX + threadId);
            String mapped = bucket.get();
            String mappedSession = existingSession(agentNum, mapped);
            if (mappedSession != null) {
                return mappedSession;
            }
        }
        if (!createIfMissing) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "续传需要有效的 threadId");
        }
        SessionDTO session = sessionCommandService.createSession(
                agentNum, "", "", operatorId, "API", context);
        if (StrUtil.isNotBlank(threadId)) {
            redissonClient.getBucket(KEY_PREFIX + threadId).set(session.getNum(), TTL);
        }
        log.info("[agui] thread mapped threadId={} sessionNum={}", threadId, session.getNum());
        return session.getNum();
    }

    private String existingSession(String agentNum, String sessionNum) {
        if (StrUtil.isBlank(sessionNum)) {
            return null;
        }
        SessionDTO dto;
        try {
            dto = sessionCommandService.getSession(sessionNum);
        } catch (BusinessException ex) {
            return null;
        }
        if (dto == null) {
            return null;
        }
        if (!StrUtil.equals(agentNum, dto.getAgentNum())) {
            throw new BusinessException(BizCode.API_KEY_AGENT_MISMATCH.getCode(),
                    "threadId 不属于该 Agent");
        }
        return dto.getNum();
    }
}
