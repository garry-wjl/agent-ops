package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.time.Duration;

/**
 * AG-UI 中断上下文存储：记录中断对应的会话/run/游标，供 resume 时恢复运行。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgUiInterruptStore {

    private static final String KEY_PREFIX = "agui:interrupt:";
    private static final Duration TTL = Duration.ofHours(24);

    private final RedissonClient redissonClient;
    private final ObjectMapper objectMapper;

    /** 中断上下文。 */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class InterruptContext {
        private String threadId;
        private String sessionNum;
        private String runId;
        private String lastEventId;
        private String requestId;
        private String replyId;
        private boolean answered;
    }

    /**
     * 保存中断上下文；失败只记日志，不阻断事件下发。
     *
     * @param context 上下文
     */
    public void save(InterruptContext context) {
        if (context == null || context.getRequestId() == null) {
            return;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(KEY_PREFIX + context.getRequestId());
            bucket.set(objectMapper.writeValueAsString(context), TTL);
        } catch (Exception ex) {
            log.warn("[agui] save interrupt failed requestId={}: {}", context.getRequestId(), ex.getMessage());
        }
    }

    /**
     * 读取中断上下文。
     *
     * @param requestId 中断 ID
     * @return 上下文；不存在返回 null
     */
    public InterruptContext get(String requestId) {
        if (requestId == null) {
            return null;
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(KEY_PREFIX + requestId);
            String raw = bucket.get();
            return raw == null ? null : objectMapper.readValue(raw, InterruptContext.class);
        } catch (Exception ex) {
            log.warn("[agui] read interrupt failed requestId={}: {}", requestId, ex.getMessage());
            return null;
        }
    }

    /**
     * 标记已应答，保证 resume 幂等。
     *
     * @param requestId 中断 ID
     */
    public void markAnswered(String requestId) {
        InterruptContext context = get(requestId);
        if (context == null || context.isAnswered()) {
            return;
        }
        context.setAnswered(true);
        save(context);
    }
}
