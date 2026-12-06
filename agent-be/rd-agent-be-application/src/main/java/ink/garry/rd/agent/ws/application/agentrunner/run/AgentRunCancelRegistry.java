package ink.garry.rd.agent.ws.application.agentrunner.run;

import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 本实例内进行中 run 的取消句柄表。
 * <p>
 * 只解决"取消请求与 producer 同实例"的快路径；跨实例取消由
 * {@link AgentRunEventStore#requestCancel(String)} 标志 + producer 轮询兜底。
 */
@Slf4j
@Component
public class AgentRunCancelRegistry {

    private final ConcurrentHashMap<String, Runnable> handles = new ConcurrentHashMap<>();

    /**
     * 登记某 run 的取消动作（一般是 dispose 出帧订阅）。
     *
     * @param runId  run 编号
     * @param cancel 取消动作
     */
    public void register(String runId, Runnable cancel) {
        if (runId == null || runId.isBlank() || cancel == null) {
            return;
        }
        handles.put(runId, cancel);
    }

    /**
     * @param runId run 编号
     */
    public void unregister(String runId) {
        if (runId == null) {
            return;
        }
        handles.remove(runId);
    }

    /**
     * 立即执行本实例的取消动作。
     *
     * @param runId run 编号
     * @return 本实例是否存在该 run 的句柄
     */
    public boolean cancel(String runId) {
        if (runId == null || runId.isBlank()) {
            return false;
        }
        Runnable cancel = handles.remove(runId);
        if (cancel == null) {
            return false;
        }
        try {
            cancel.run();
        } catch (RuntimeException ex) {
            log.warn("[AgentRunCancelRegistry] cancel failed runId={}: {}", runId, ex.toString());
        }
        return true;
    }
}
