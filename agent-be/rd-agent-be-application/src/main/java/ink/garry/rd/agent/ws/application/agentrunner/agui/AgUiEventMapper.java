package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 把平台 run 事件（{@link AgentRunStreamEvent}）翻译成 AG-UI 事件。
 * <p>
 * 只产出 AG-UI 规范事件（RUN_* / TEXT_MESSAGE_* / REASONING_* / TOOL_CALL_* /
 * STATE_SNAPSHOT / CUSTOM）；平台私有信息（沙箱状态、HITL 表单等）走 CUSTOM。
 * <p>
 * 非线程安全：每个 SSE 订阅一个实例。
 */
public class AgUiEventMapper {

    private final ObjectMapper mapper;
    private final String clientThreadId;
    private final JsonNode inputState;
    private final String runIdHint;

    private String threadId;
    private String runId;
    private String openTextId;
    private String openReasoningId;
    private JsonNode usage;
    private boolean textEmitted;
    private boolean stateEmitted;
    private boolean runStarted;
    private boolean finished;
    private int generatedId;
    /** 已下发的文本，用于丢弃引擎对完整消息的二次重放 */
    private final Map<String, StringBuilder> textBuffers = new HashMap<>();

    /**
     * @param mapper          JSON
     * @param clientThreadId  客户端传入的 threadId；优先原样回传
     * @param inputState      客户端 state，非空时在 RUN_STARTED 后回传 STATE_SNAPSHOT
     */
    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState) {
        this(mapper, clientThreadId, inputState, null);
    }

    /**
     * @param mapper         JSON
     * @param clientThreadId 客户端 threadId
     * @param inputState     客户端 state
     * @param runIdHint      续传场景的 runId（来自 lastEventId 前缀或客户端 runId）
     */
    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState,
                           String runIdHint) {
        this.mapper = mapper;
        this.clientThreadId = clientThreadId;
        this.inputState = inputState;
        this.runIdHint = runIdHint;
    }

    /**
     * 翻译单条 run 事件。
     *
     * @param event run 事件
     * @return 需要下发的 AG-UI 事件（可能多条）
     */
    public List<ObjectNode> map(AgentRunStreamEvent event) {
        List<ObjectNode> out = new ArrayList<>();
        if (event == null) {
            return out;
        }
        JsonNode data = parse(event.getData());
        String name = event.getEvent();
        if (StrUtil.isBlank(name)) {
            dispatchBusiness(data, out);
            return out;
        }
        switch (name) {
            case "run_started" -> {
                runId = StrUtil.blankToDefault(text(data, "runId"), runId);
                threadId = StrUtil.isNotBlank(clientThreadId)
                        ? clientThreadId : text(data, "sessionNum");
                runStarted = true;
                out.add(base("RUN_STARTED")
                        .put("threadId", StrUtil.blankToDefault(threadId, ""))
                        .put("runId", StrUtil.blankToDefault(runId, "")));
                if (inputState != null && !inputState.isNull() && !stateEmitted) {
                    ObjectNode snapshot = base("STATE_SNAPSHOT");
                    snapshot.set("snapshot", inputState);
                    out.add(snapshot);
                    stateEmitted = true;
                }
            }
            case "Sandbox.Status" -> out.add(custom("agentops.sandbox_status", data));
            case "user_input.required" -> out.add(custom("agentops.user_input_required", data));
            case "user_input.accepted" -> out.add(custom("agentops.user_input_accepted", data));
            case "user_input.rejected" -> out.add(custom("agentops.user_input_rejected", data));
            case "run_finished" -> finish(data, out);
            default -> out.add(custom("agentops." + name, data));
        }
        return out;
    }

    /**
     * 流自然结束但没收到 run_finished 时的兜底终止事件。
     *
     * @return 终止事件；已正常终止则为空
     */
    public List<ObjectNode> finish() {
        if (finished) {
            return List.of();
        }
        List<ObjectNode> out = new ArrayList<>();
        closeAll(out);
        ensureRunStarted(out);
        finished = true;
        out.add(base("RUN_ERROR")
                .put("message", "run ended unexpectedly")
                .put("code", "RUN_ABORTED"));
        return out;
    }

    /** 续传可能不重放 run_started：终止前补一条，保证 AG-UI 生命周期完整。 */
    private void ensureRunStarted(List<ObjectNode> out) {
        if (runStarted) {
            return;
        }
        threadId = StrUtil.isNotBlank(threadId) ? threadId : clientThreadId;
        runId = StrUtil.isNotBlank(runId) ? runId : runIdHint;
        runStarted = true;
        out.add(base("RUN_STARTED")
                .put("threadId", StrUtil.blankToDefault(threadId, ""))
                .put("runId", StrUtil.blankToDefault(runId, "")));
    }

    private void dispatchBusiness(JsonNode data, List<ObjectNode> out) {
        String type = text(data, "type");
        if (StrUtil.isBlank(type)) {
            return;
        }
        switch (type) {
            case "REASONING" -> reasoning(data, out);
            case "TOOL_RESULT" -> toolResult(data, out);
            case "HINT" -> out.add(custom("agentops.hint",
                    data.has("message") ? data.get("message") : data));
            case "SUMMARY" -> summary(data, out);
            case "AGENT_RESULT" -> agentResult(data, out);
            default -> {
                // ALL 等服务端过滤事件直接忽略
            }
        }
    }

    private void reasoning(JsonNode data, List<ObjectNode> out) {
        JsonNode message = data.path("message");
        String messageId = messageId(data, message);
        boolean last = data.path("isLast").asBoolean(false);
        for (JsonNode block : message.path("content")) {
            String type = text(block, "type");
            if ("text".equals(type)) {
                String delta = text(block, "text");
                if (shouldEmitText(messageId, delta)) {
                    ensureText(messageId, out);
                    out.add(base("TEXT_MESSAGE_CONTENT")
                            .put("messageId", messageId)
                            .put("delta", delta));
                }
            } else if ("thinking".equals(type)) {
                ensureReasoning(messageId, out);
                String delta = block.hasNonNull("thinking")
                        ? text(block, "thinking") : text(block, "text");
                out.add(base("REASONING_MESSAGE_CONTENT")
                        .put("messageId", reasoningId(messageId))
                        .put("delta", delta == null ? "" : delta));
            } else if ("tool_use".equals(type)) {
                toolUse(messageId, block, out);
            }
        }
        if (data.has("usage")) {
            usage = data.get("usage");
        }
        if (last) {
            closeText(out);
            closeReasoning(out);
        }
    }

    private void toolUse(String messageId, JsonNode block, List<ObjectNode> out) {
        String toolCallId = StrUtil.blankToDefault(text(block, "id"),
                "call-" + (++generatedId));
        ObjectNode start = base("TOOL_CALL_START")
                .put("toolCallId", toolCallId)
                .put("toolCallName", StrUtil.blankToDefault(text(block, "name"), "unknown"));
        if (StrUtil.isNotBlank(messageId)) {
            start.put("parentMessageId", messageId);
        }
        out.add(start);
        JsonNode args = block.has("input") ? block.get("input") : block.path("arguments");
        out.add(base("TOOL_CALL_ARGS")
                .put("toolCallId", toolCallId)
                .put("delta", args == null || args.isNull() ? "{}" : args.toString()));
        out.add(base("TOOL_CALL_END").put("toolCallId", toolCallId));
    }

    private void toolResult(JsonNode data, List<ObjectNode> out) {
        JsonNode message = data.path("message");
        String messageId = messageId(data, message);
        for (JsonNode block : message.path("content")) {
            String type = text(block, "type");
            if (!"tool_result".equals(type)) {
                continue;
            }
            String toolCallId = text(block, "id");
            if (StrUtil.isBlank(toolCallId)) {
                continue;
            }
            ObjectNode result = base("TOOL_CALL_RESULT")
                    .put("toolCallId", toolCallId)
                    .put("role", "tool");
            if (StrUtil.isNotBlank(messageId)) {
                result.put("messageId", messageId);
            }
            JsonNode content = block.has("output") ? block.get("output")
                    : block.has("content") ? block.get("content") : block;
            result.set("content", content);
            out.add(result);
        }
    }

    private void summary(JsonNode data, List<ObjectNode> out) {
        JsonNode message = data.path("message");
        String text = textOf(message.path("content"));
        if (StrUtil.isBlank(text)) {
            return;
        }
        String messageId = StrUtil.blankToDefault(messageId(data, message),
                "summary-" + (++generatedId));
        out.add(base("TEXT_MESSAGE_START").put("messageId", messageId).put("role", "assistant"));
        out.add(base("TEXT_MESSAGE_CONTENT").put("messageId", messageId).put("delta", text));
        out.add(base("TEXT_MESSAGE_END").put("messageId", messageId));
        textEmitted = true;
    }

    private void agentResult(JsonNode data, List<ObjectNode> out) {
        JsonNode message = data.path("message");
        if (message.has("usage")) {
            usage = message.get("usage");
        }
        if (!textEmitted) {
            String text = textOf(message.path("content"));
            if (StrUtil.isNotBlank(text)) {
                String messageId = StrUtil.blankToDefault(messageId(data, message),
                        "msg-" + (++generatedId));
                out.add(base("TEXT_MESSAGE_START").put("messageId", messageId).put("role", "assistant"));
                out.add(base("TEXT_MESSAGE_CONTENT").put("messageId", messageId).put("delta", text));
                out.add(base("TEXT_MESSAGE_END").put("messageId", messageId));
                textEmitted = true;
            }
        }
        closeAll(out);
    }

    private void finish(JsonNode data, List<ObjectNode> out) {
        closeAll(out);
        ensureRunStarted(out);
        String status = text(data, "status");
        if ("FAILED".equals(status)) {
            String message = StrUtil.blankToDefault(text(data, "message"), "run failed");
            out.add(base("RUN_ERROR").put("message", message).put("code", "RUN_FAILED"));
        } else {
            ObjectNode finishedEvent = base("RUN_FINISHED")
                    .put("threadId", StrUtil.blankToDefault(threadId, ""))
                    .put("runId", StrUtil.blankToDefault(runId, ""));
            ObjectNode outcome = finishedEvent.putObject("outcome");
            outcome.put("type", "success");
            ObjectNode metadata = finishedEvent.putObject("metadata");
            if ("CANCELLED".equals(status)) {
                metadata.put("status", "CANCELLED");
            }
            if (usage != null) {
                metadata.set("usage", usage);
            }
            out.add(finishedEvent);
        }
        finished = true;
    }

    private boolean shouldEmitText(String messageId, String delta) {
        if (StrUtil.isBlank(delta)) {
            return false;
        }
        StringBuilder buffer = textBuffers.computeIfAbsent(messageId, key -> new StringBuilder());
        if (buffer.length() > 0 && delta.contentEquals(buffer)) {
            // 引擎会在流式输出后再重放一次完整消息，丢弃重复
            return false;
        }
        buffer.append(delta);
        return true;
    }

    private void ensureText(String messageId, List<ObjectNode> out) {
        if (messageId.equals(openTextId)) {
            return;
        }
        closeText(out);
        openTextId = messageId;
        out.add(base("TEXT_MESSAGE_START").put("messageId", messageId).put("role", "assistant"));
        textEmitted = true;
    }

    private void closeText(List<ObjectNode> out) {
        if (openTextId == null) {
            return;
        }
        out.add(base("TEXT_MESSAGE_END").put("messageId", openTextId));
        openTextId = null;
    }

    private void ensureReasoning(String messageId, List<ObjectNode> out) {
        if (messageId.equals(openReasoningId)) {
            return;
        }
        closeReasoning(out);
        openReasoningId = messageId;
        String reasoningId = reasoningId(messageId);
        out.add(base("REASONING_START").put("messageId", reasoningId));
        out.add(base("REASONING_MESSAGE_START").put("messageId", reasoningId).put("role", "reasoning"));
    }

    private void closeReasoning(List<ObjectNode> out) {
        if (openReasoningId == null) {
            return;
        }
        String reasoningId = reasoningId(openReasoningId);
        out.add(base("REASONING_MESSAGE_END").put("messageId", reasoningId));
        out.add(base("REASONING_END").put("messageId", reasoningId));
        openReasoningId = null;
    }

    private void closeAll(List<ObjectNode> out) {
        closeText(out);
        closeReasoning(out);
    }

    private String reasoningId(String messageId) {
        return messageId + "-reasoning";
    }

    private String messageId(JsonNode data, JsonNode message) {
        String id = text(message, "id");
        if (StrUtil.isBlank(id)) {
            id = text(data, "messageId");
        }
        if (StrUtil.isBlank(id)) {
            id = "msg-" + (++generatedId);
        }
        return id;
    }

    private String textOf(JsonNode content) {
        if (content == null) {
            return null;
        }
        if (content.isTextual()) {
            return content.asText();
        }
        if (!content.isArray()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (JsonNode block : content) {
            if (block != null && "text".equals(text(block, "type")) && block.hasNonNull("text")) {
                sb.append(block.get("text").asText());
            }
        }
        return sb.toString();
    }

    private ObjectNode custom(String name, JsonNode value) {
        ObjectNode event = base("CUSTOM").put("name", name);
        event.set("value", value == null || value.isNull() ? mapper.createObjectNode() : value);
        return event;
    }

    private ObjectNode base(String type) {
        return mapper.createObjectNode().put("type", type).put("timestamp", System.currentTimeMillis());
    }

    private JsonNode parse(String raw) {
        if (StrUtil.isBlank(raw)) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(raw);
        } catch (Exception ex) {
            ObjectNode wrapper = mapper.createObjectNode();
            wrapper.put("raw", raw);
            return wrapper;
        }
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.get(field).asText();
    }
}
