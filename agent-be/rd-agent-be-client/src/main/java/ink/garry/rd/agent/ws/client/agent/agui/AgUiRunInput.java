package ink.garry.rd.agent.ws.client.agent.agui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;

/**
 * AG-UI {@code RunAgentInput} 请求体。
 * <p>
 * 字段与 <a href="https://docs.ag-ui.com/">AG-UI</a> 规范对齐；平台扩展统一放在
 * {@link #forwardedProps}（attachments / context / operatorId / resume / lastEventId）。
 */
@Data
public class AgUiRunInput {

    /** 会话线程标识；为空表示由平台新建并回传 */
    private String threadId;

    /** 本轮运行标识；为空由平台生成 */
    private String runId;

    /** 可选：父 run（分支/时间旅行） */
    private String parentRunId;

    /** 对话消息（取最后一条 user 消息作为本轮输入） */
    private List<Message> messages = new ArrayList<>();

    /** 客户端工具定义（平台不执行客户端工具，按协议透传保留） */
    private List<Tool> tools = new ArrayList<>();

    /** 调用上下文（description 作为变量名） */
    private List<ContextItem> context = new ArrayList<>();

    /** 前端状态快照；平台不使用，但会在流开始时原样回传 STATE_SNAPSHOT */
    private Object state;

    /** AG-UI 中断恢复数据（interrupt resume） */
    private List<ResumeItem> resume = new ArrayList<>();

    /** 平台扩展参数 */
    private Map<String, Object> forwardedProps = new LinkedHashMap<>();

    /** AG-UI 消息。 */
    @Data
    public static class Message {
        private String id;
        private String role;
        /** string 或 content part 数组 */
        private Object content;
    }

    /** AG-UI 工具定义。 */
    @Data
    public static class Tool {
        private String name;
        private String description;
        private Object parameters;
    }

    /** AG-UI 上下文项。 */
    @Data
    public static class ContextItem {
        private String description;
        private Object value;
    }

    /** AG-UI 中断恢复项。 */
    @Data
    public static class ResumeItem {
        private String interruptId;
        private String status;
        private Object payload;
        private Map<String, Object> metadata;
    }
}
