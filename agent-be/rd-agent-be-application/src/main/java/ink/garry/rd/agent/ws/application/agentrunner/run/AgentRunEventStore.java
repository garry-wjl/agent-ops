package ink.garry.rd.agent.ws.application.agentrunner.run;

import java.util.List;
import java.util.Optional;

/**
 * Agent run 事件缓冲（Redis Stream）与元数据存取。
 */
public interface AgentRunEventStore {

    /**
     * 创建 RUNNING run，并登记 session → run 索引。
     *
     * @param runId      run 编号
     * @param sessionNum 会话编号
     * @param agentNum   Agent 编号
     */
    void createRun(String runId, String sessionNum, String agentNum);

    /**
     * 追加一帧事件（seq 由调用方分配，须单调递增）。
     *
     * @param runId run 编号
     * @param seq   序号
     * @param event SSE event 名，可空
     * @param data  JSON data
     */
    void append(String runId, long seq, String event, String data);

    /**
     * 标记 run 终态并清理 session 进行中索引。
     *
     * @param runId  run 编号
     * @param status 终态
     */
    void complete(String runId, AgentRunStatus status);

    /**
     * @param sessionNum 会话编号
     * @return 进行中的 runId，无则 empty
     */
    Optional<String> findRunningRunId(String sessionNum);

    /**
     * 登记用户取消请求（跨实例可见）；producer 侧轮询到后终止本轮。
     *
     * @param runId run 编号
     */
    void requestCancel(String runId);

    /**
     * @param runId run 编号
     * @return 是否已有用户取消请求
     */
    boolean isCancelRequested(String runId);

    /**
     * @param runId run 编号
     * @return 元数据，不存在则 empty
     */
    Optional<AgentRunMeta> getMeta(String runId);

    /**
     * 续期运行中 run 的存储 TTL。
     * <p>
     * 长任务期间可能长时间没有业务帧，仅靠 append 续期会让 meta/stream 过期；
     * 引擎心跳到达时调用本方法延长保留期。
     *
     * @param runId run 编号
     */
    default void touch(String runId) {
        // 默认无操作，便于测试替身
    }

    /**
     * 读取 seq &gt; afterSeq 的已缓冲事件（按 seq 升序）。
     * 新 run 每次最多返回一页；要续的序号已被裁掉时抛出游标过期。
     *
     * @param runId    run 编号
     * @param afterSeq 已确认序号
     * @return 事件列表
     */
    List<AgentRunStreamEvent> listAfter(String runId, long afterSeq);

    /**
     * run 元数据。
     */
    record AgentRunMeta(
            String runId,
            String sessionNum,
            String agentNum,
            AgentRunStatus status,
            long lastSeq
    ) {
    }
}
