package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 把平台 run 事件翻译成 AG-UI 事件。
 * <p>
 * 覆盖：生命周期、文本/思考/工具、STATE_SNAPSHOT/STATE_DELTA、MESSAGES_SNAPSHOT、
 * HITL interrupt（RUN_FINISHED outcome=interrupt）、子 Agent 生命周期；平台私有信息
 * （沙箱状态、表单原文等）走 CUSTOM。非线程安全：每个 SSE 订阅一个实例。
 */
public class AgUiEventMapper {

    /** 视为子 Agent 调用的工具名 */
    private static final Set<String> SUBAGENT_TOOLS = Set.of("task", "subagent", "delegate", "spawn_agent");

    private final ObjectMapper mapper;
    private final String clientThreadId;
    private final JsonNode inputState;
    private final String runIdHint;
    private final List<ObjectNode> snapshotMessages;
    /**
     * 调试台模式：HITL 中断只发 CUSTOM 事件，保持同一 SSE 连接等待表单回传后续跑，
     * 不按 AG-UI 规范以 RUN_FINISHED(outcome=interrupt) 收口。
     */
    private final boolean keepStreamOnInterrupt;

    private final ObjectNode stateDoc;
    private final Set<String> subagentRuns = new LinkedHashSet<>();
    private final Map<String, String> toolToSubagent = new HashMap<>();
    private final Set<String> emittedToolCalls = new LinkedHashSet<>();
    private final Map<String, StringBuilder> textBuffers = new HashMap<>();
    /** 已按增量转发的 messageId；isLast 聚合快照会整段重放，跳过避免重复 */
    private final Set<String> chunkedMessageIds = new LinkedHashSet<>();
    /** child session → subagent 归属（toolCallId 或 childSessionId） */
    private final Map<String, String> childToSubagent = new HashMap<>();
    /** 已发起但尚未绑定 child session 的 subagent 工具调用 */
    private final Map<String, String> pendingSubagentTools = new java.util.LinkedHashMap<>();
    private final Map<String, String> subagentNames = new HashMap<>();
    private final Map<String, String> subagentSessions = new HashMap<>();
    private final Set<String> runningSubagents = new LinkedHashSet<>();

    private String threadId;
    private String runId;
    private String openTextId;
    private String openReasoningId;
    private JsonNode usage;
    private boolean textEmitted;
    private boolean stateEmitted;
    private boolean runStarted;
    private boolean finished;
    private boolean interrupted;
    private int generatedId;

    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState) {
        this(mapper, clientThreadId, inputState, null, null);
    }

    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState,
                           String runIdHint) {
        this(mapper, clientThreadId, inputState, runIdHint, null);
    }

    /**
     * @param mapper         JSON
     * @param clientThreadId 客户端 threadId
     * @param inputState     客户端 state
     * @param runIdHint      续传场景的 runId
     * @param inputMessages  请求 messages，用于 MESSAGES_SNAPSHOT
     */
    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState,
                           String runIdHint, List<AgUiRunInput.Message> inputMessages) {
        this(mapper, clientThreadId, inputState, runIdHint, inputMessages, false);
    }

    /**
     * @param keepStreamOnInterrupt true：HITL 中断保持连接（调试台内部调用）
     */
    public AgUiEventMapper(ObjectMapper mapper, String clientThreadId, JsonNode inputState,
                           String runIdHint, List<AgUiRunInput.Message> inputMessages,
                           boolean keepStreamOnInterrupt) {
        this.mapper = mapper;
        this.clientThreadId = clientThreadId;
        this.inputState = inputState;
        this.runIdHint = runIdHint;
        this.snapshotMessages = toMessageNodes(inputMessages);
        this.keepStreamOnInterrupt = keepStreamOnInterrupt;
        this.stateDoc = inputState != null && inputState.isObject()
                ? inputState.deepCopy() : mapper.createObjectNode();
    }

    /**
     * 续传场景：在重放事件前补发 RUN_STARTED（中断恢复不重放 run_started）。
     *
     * @return 起始事件
     */
    public List<ObjectNode> start() {
        List<ObjectNode> out = new ArrayList<>();
        ensureRunStarted(out);
        return out;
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
                    snapshot.set("snapshot", stateDoc);
                    out.add(snapshot);
                    stateEmitted = true;
                }
                if (!snapshotMessages.isEmpty()) {
                    ObjectNode messages = base("MESSAGES_SNAPSHOT");
                    ArrayNode array = mapper.createArrayNode();
                    snapshotMessages.forEach(array::add);
                    messages.set("messages", array);
                    out.add(messages);
                }
            }
            case "Sandbox.Status" -> {
                out.add(custom("agentops.sandbox_status", data));
                emitStateDelta("/sandbox", data, stateDoc.has("sandbox"), out);
                stateDoc.set("sandbox", data);
            }
            case "user_input.required" -> interrupt(data, out);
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
     * @return 终止事件；已正常终止/已中断则为空
     */
    public List<ObjectNode> finish() {
        if (finished) {
            return List.of();
        }
        List<ObjectNode> out = new ArrayList<>();
        closeAll(out);
        ensureRunStarted(out);
        detachRunningSubagents(out);
        finished = true;
        out.add(base("RUN_ERROR")
                .put("message", "run ended unexpectedly")
                .put("code", "RUN_ABORTED"));
        return out;
    }

    /**
     * 是否为 HITL 中断（服务层据此在发出 interrupt 后关闭 SSE）。
     *
     * @return 是否中断
     */
    public boolean isInterrupted() {
        return interrupted;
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
        String child = childSessionId(data);
        String subagentRunId = child != null
                ? bindChildSubagent(child, out) : ensureExplicitSubagent(data, out);
        // 引擎在收尾时用 isLast 重放整条消息；已按增量转发的直接跳过内容
        boolean replaySnapshot = last && chunkedMessageIds.contains(messageId);
        if (!replaySnapshot) {
            for (JsonNode block : message.path("content")) {
                String type = text(block, "type");
                if ("text".equals(type)) {
                    String delta = text(block, "text");
                    if (shouldEmitText(messageId, delta)) {
                        ensureText(messageId, out);
                        out.add(tag(base("TEXT_MESSAGE_CONTENT")
                                .put("messageId", messageId)
                                .put("delta", delta), subagentRunId));
                    }
                } else if ("thinking".equals(type)) {
                    ensureReasoning(messageId, out);
                    String delta = block.hasNonNull("thinking")
                            ? text(block, "thinking") : text(block, "text");
                    out.add(tag(base("REASONING_MESSAGE_CONTENT")
                            .put("messageId", reasoningId(messageId))
                            .put("delta", delta == null ? "" : delta), subagentRunId));
                } else if ("tool_use".equals(type)) {
                    toolUse(messageId, block, subagentRunId, out);
                }
            }
        }
        if (!last) {
            chunkedMessageIds.add(messageId);
        }
        if (data.has("usage")) {
            usage = data.get("usage");
        }
        if (last) {
            closeText(out);
            closeReasoning(out);
            // 子 Agent 没有独立的完成事件，isLast 只关闭父消息，不做子 Agent 完成
            if (child == null) {
                finishExplicitSubagent(subagentRunId, out);
            }
        }
    }

    private void toolUse(String messageId, JsonNode block, String explicitSubagent, List<ObjectNode> out) {
        String toolCallId = StrUtil.blankToDefault(text(block, "id"),
                "call-" + (++generatedId));
        if (!emittedToolCalls.add(toolCallId)) {
            // 引擎会重放完整消息，同一 toolCallId 只下发一次
            return;
        }
        String toolName = StrUtil.blankToDefault(text(block, "name"), "unknown");
        String subagentRunId = explicitSubagent;
        if (subagentRunId == null && SUBAGENT_TOOLS.contains(toolName.toLowerCase())) {
            subagentRunId = toolCallId;
            toolToSubagent.put(toolCallId, subagentRunId);
            String name = subagentName(block, toolName);
            pendingSubagentTools.put(toolCallId, name);
            subagentNames.put(toolCallId, name);
            runningSubagents.add(toolCallId);
            ObjectNode started = base("SUBAGENT_STARTED")
                    .put("subagentRunId", subagentRunId)
                    .put("name", name)
                    .put("parentToolCallId", toolCallId);
            if (StrUtil.isNotBlank(messageId)) {
                started.put("parentMessageId", messageId);
            }
            out.add(started);
            subagentRuns.add(subagentRunId);
            updateSubagentState(subagentRunId, name, "running", null, out);
        }
        ObjectNode start = base("TOOL_CALL_START")
                .put("toolCallId", toolCallId)
                .put("toolCallName", toolName);
        if (StrUtil.isNotBlank(messageId)) {
            start.put("parentMessageId", messageId);
        }
        JsonNode args = block.has("input") ? block.get("input") : block.path("arguments");
        out.add(tag(start, subagentRunId));
        out.add(tag(base("TOOL_CALL_ARGS")
                .put("toolCallId", toolCallId)
                .put("delta", args == null || args.isNull() ? "{}" : args.toString()), subagentRunId));
        out.add(tag(base("TOOL_CALL_END").put("toolCallId", toolCallId), subagentRunId));
    }

    private void toolResult(JsonNode data, List<ObjectNode> out) {
        JsonNode message = data.path("message");
        String messageId = messageId(data, message);
        String child = childSessionId(data);
        String childSubagent = child == null ? null : bindChildSubagent(child, out);
        String explicitSubagent = child == null ? ensureExplicitSubagent(data, out) : null;
        for (JsonNode block : message.path("content")) {
            String type = text(block, "type");
            if (!"tool_result".equals(type)) {
                continue;
            }
            String toolCallId = text(block, "id");
            if (StrUtil.isBlank(toolCallId)) {
                continue;
            }
            String subagentRunId = toolToSubagent.get(toolCallId);
            if (subagentRunId == null) {
                subagentRunId = childSubagent != null ? childSubagent : explicitSubagent;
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
            out.add(tag(result, subagentRunId));
            if (toolToSubagent.containsKey(toolCallId)) {
                handleSubagentToolResult(toolCallId, content, out);
            }
        }
        if (data.path("isLast").asBoolean(false) && explicitSubagent != null) {
            finishExplicitSubagent(explicitSubagent, out);
        }
    }

    /**
     * 子 Agent 工具返回：带 sessionID 视为后台运行（不伪造完成）；否则视为同步完成。
     */
    private void handleSubagentToolResult(String toolCallId, JsonNode content, List<ObjectNode> out) {
        String outputText = resultText(content);
        String sessionId = extractSessionId(outputText);
        if (sessionId != null) {
            childToSubagent.put(sessionId, toolCallId);
            pendingSubagentTools.remove(toolCallId);
            subagentSessions.put(toolCallId, sessionId);
            updateSubagentState(toolCallId, subagentNames.get(toolCallId), "running", sessionId, out);
            return;
        }
        ObjectNode finished = base("SUBAGENT_FINISHED").put("subagentRunId", toolCallId);
        finished.set("result", content);
        out.add(finished);
        updateSubagentState(toolCallId, subagentNames.get(toolCallId), "completed",
                subagentSessions.get(toolCallId), out);
        runningSubagents.remove(toolCallId);
        toolToSubagent.remove(toolCallId);
    }

    /**
     * 绑定 child session 到 subagent：优先复用已发起的 subagent 工具调用，否则按 child 独立归属。
     */
    private String bindChildSubagent(String childSession, List<ObjectNode> out) {
        String existing = childToSubagent.get(childSession);
        if (existing != null) {
            return existing;
        }
        String toolCallId = pendingSubagentTools.isEmpty()
                ? null : pendingSubagentTools.keySet().iterator().next();
        if (toolCallId != null) {
            childToSubagent.put(childSession, toolCallId);
            pendingSubagentTools.remove(toolCallId);
            subagentSessions.put(toolCallId, childSession);
            updateSubagentState(toolCallId, subagentNames.get(toolCallId), "running", childSession, out);
            return toolCallId;
        }
        childToSubagent.put(childSession, childSession);
        subagentNames.put(childSession, "subagent");
        runningSubagents.add(childSession);
        out.add(base("SUBAGENT_STARTED")
                .put("subagentRunId", childSession)
                .put("name", "subagent"));
        updateSubagentState(childSession, "subagent", "running", childSession, out);
        return childSession;
    }

    private String childSessionId(JsonNode data) {
        String fromMessage = text(data.path("message").path("metadata"), META_SUBAGENT_SESSION);
        if (StrUtil.isNotBlank(fromMessage)) {
            return fromMessage;
        }
        return text(data.path("metadata"), META_SUBAGENT_SESSION);
    }

    private static final String META_SUBAGENT_SESSION = "agentops.subagent.sessionId";

    private String resultText(JsonNode content) {
        StringBuilder sb = new StringBuilder();
        collectText(content, sb);
        return sb.toString();
    }

    private void collectText(JsonNode node, StringBuilder sb) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isTextual()) {
            sb.append(node.asText());
            return;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                collectText(item, sb);
            }
            return;
        }
        if (node.isObject()) {
            if (node.hasNonNull("text")) {
                sb.append(node.get("text").asText());
            } else if (node.has("content")) {
                collectText(node.get("content"), sb);
            }
        }
    }

    private String extractSessionId(String text) {
        if (StrUtil.isBlank(text)) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)sessionID\\s*[:=]\\s*([A-Za-z0-9_-]+)").matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 更新 /subagents 状态并以 STATE_DELTA 下发。 */
    private void updateSubagentState(String id, String name, String status, String sessionId,
                                     List<ObjectNode> out) {
        ObjectNode subs = stateDoc.has("subagents") && stateDoc.get("subagents").isObject()
                ? (ObjectNode) stateDoc.get("subagents") : stateDoc.putObject("subagents");
        boolean existed = subs.has(id);
        ObjectNode entry = mapper.createObjectNode().put("id", id).put("status", status);
        String effectiveName = name;
        String effectiveSession = sessionId;
        if (existed) {
            ObjectNode previous = (ObjectNode) subs.get(id);
            if (effectiveName == null && previous.hasNonNull("name")) {
                effectiveName = previous.get("name").asText();
            }
            if (effectiveSession == null && previous.hasNonNull("sessionId")) {
                effectiveSession = previous.get("sessionId").asText();
            }
        }
        if (effectiveName != null) {
            entry.put("name", effectiveName);
        }
        if (effectiveSession != null) {
            entry.put("sessionId", effectiveSession);
        }
        entry.put("updatedAt", System.currentTimeMillis());
        emitStateDelta("/subagents/" + id, entry, existed, out);
        subs.set(id, entry);
    }

    /** 本轮结束：仍在运行的子 Agent 标记 detached（不伪造 SUBAGENT_FINISHED）。 */
    private void detachRunningSubagents(List<ObjectNode> out) {
        for (String id : new ArrayList<>(runningSubagents)) {
            String sessionId = subagentSessions.get(id);
            updateSubagentState(id, subagentNames.get(id), "detached", sessionId, out);
            ObjectNode value = mapper.createObjectNode().put("subagentRunId", id);
            if (sessionId != null) {
                value.put("sessionId", sessionId);
            }
            out.add(custom("agentops.subagent_detached", value));
        }
        runningSubagents.clear();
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
        finishExplicitSubagent(ensureExplicitSubagent(data, out), out);
    }

    private void interrupt(JsonNode data, List<ObjectNode> out) {
        closeAll(out);
        ensureRunStarted(out);
        out.add(custom("agentops.user_input_required", data));
        // 规范要求：中断边界前先发 State/Messages 快照
        ObjectNode stateSnapshot = base("STATE_SNAPSHOT");
        stateSnapshot.set("snapshot", stateDoc);
        out.add(stateSnapshot);
        ObjectNode messages = base("MESSAGES_SNAPSHOT");
        messages.set("messages", snapshotWithAssistant());
        out.add(messages);

        String requestId = firstNonBlank(text(data, "requestId"), text(data, "replyId"),
                "interrupt-" + (++generatedId));
        String replyId = text(data, "replyId");
        String toolCallId = text(data, "toolCallId");
        JsonNode form = data.path("form");
        ObjectNode interrupt = mapper.createObjectNode()
                .put("id", requestId)
                .put("reason", StrUtil.isNotBlank(toolCallId) ? "tool_call" : "input_required")
                .put("message", interruptMessage(form));
        if (StrUtil.isNotBlank(toolCallId)) {
            interrupt.put("toolCallId", toolCallId);
        }
        interrupt.set("responseSchema", formSchema(form));
        ObjectNode metadata = interrupt.putObject("metadata");
        ObjectNode agentops = metadata.putObject("agentops");
        agentops.put("requestId", requestId);
        agentops.put("replyId", replyId);
        agentops.put("toolCallId", toolCallId);
        agentops.put("sessionNum", text(data, "sessionNum"));
        agentops.put("runId", StrUtil.blankToDefault(text(data, "runId"), runId));
        agentops.set("form", form);

        interrupted = true;
        if (keepStreamOnInterrupt) {
            // 调试台：表单回传走既有 user-input/respond，同一 SSE 连接继续推送续跑帧
            return;
        }
        ObjectNode finishedEvent = base("RUN_FINISHED")
                .put("threadId", StrUtil.blankToDefault(threadId, ""))
                .put("runId", StrUtil.blankToDefault(runId, ""));
        ObjectNode outcome = finishedEvent.putObject("outcome");
        outcome.put("type", "interrupt");
        outcome.putArray("interrupts").add(interrupt);
        out.add(finishedEvent);
        finished = true;
    }

    private void finish(JsonNode data, List<ObjectNode> out) {
        closeAll(out);
        ensureRunStarted(out);
        detachRunningSubagents(out);
        String status = text(data, "status");
        if ("FAILED".equals(status)) {
            String message = StrUtil.blankToDefault(text(data, "message"), "run failed");
            out.add(base("RUN_ERROR").put("message", message).put("code", "RUN_FAILED"));
        } else {
            emitRunStateDelta(status, out);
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

    private void emitRunStateDelta(String status, List<ObjectNode> out) {
        ObjectNode run = mapper.createObjectNode()
                .put("runId", StrUtil.blankToDefault(runId, ""))
                .put("status", StrUtil.blankToDefault(status, "DONE"));
        emitStateDelta("/run", run, stateDoc.has("run"), out);
        stateDoc.set("run", run);
        if (usage != null) {
            emitStateDelta("/usage", usage, stateDoc.has("usage"), out);
            stateDoc.set("usage", usage);
        }
    }

    private void emitStateDelta(String path, JsonNode value, boolean existed, List<ObjectNode> out) {
        ArrayNode patch = mapper.createArrayNode();
        ObjectNode op = patch.addObject();
        op.put("op", existed ? "replace" : "add");
        op.put("path", path);
        op.set("value", value);
        ObjectNode delta = base("STATE_DELTA");
        delta.set("delta", patch);
        out.add(delta);
    }

    private ArrayNode snapshotWithAssistant() {
        ArrayNode array = mapper.createArrayNode();
        snapshotMessages.forEach(array::add);
        String assistantText = null;
        for (StringBuilder buffer : textBuffers.values()) {
            if (buffer != null && buffer.length() > 0) {
                assistantText = buffer.toString();
            }
        }
        if (StrUtil.isNotBlank(assistantText)) {
            array.add(mapper.createObjectNode()
                    .put("id", "assistant-" + (++generatedId))
                    .put("role", "assistant")
                    .put("content", assistantText));
        }
        return array;
    }

    private String ensureExplicitSubagent(JsonNode data, List<ObjectNode> out) {
        String subagentRunId = text(data, "subagentRunId");
        if (StrUtil.isBlank(subagentRunId)) {
            return null;
        }
        if (subagentRuns.add(subagentRunId)) {
            String name = firstNonBlank(text(data, "subagentName"), text(data, "name"), subagentRunId);
            out.add(base("SUBAGENT_STARTED").put("subagentRunId", subagentRunId).put("name", name));
        }
        return subagentRunId;
    }

    private void finishExplicitSubagent(String subagentRunId, List<ObjectNode> out) {
        if (subagentRunId == null || !subagentRuns.remove(subagentRunId)) {
            return;
        }
        out.add(base("SUBAGENT_FINISHED").put("subagentRunId", subagentRunId));
    }

    private ObjectNode tag(ObjectNode event, String subagentRunId) {
        if (subagentRunId != null) {
            event.put("subagentRunId", subagentRunId);
        }
        return event;
    }

    private String subagentName(JsonNode block, String toolName) {
        JsonNode input = block.has("input") ? block.get("input") : block.path("arguments");
        String name = firstNonBlank(text(input, "subagent_type"), text(input, "agent"),
                text(input, "name"), text(input, "description"));
        return StrUtil.blankToDefault(name, toolName);
    }

    private String interruptMessage(JsonNode form) {
        String title = firstNonBlank(text(form, "title"), text(form, "description"),
                text(form, "message"));
        return StrUtil.blankToDefault(title, "需要用户补充信息");
    }

    private ObjectNode formSchema(JsonNode form) {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        JsonNode fields = form.path("fields");
        if (!fields.isArray() || fields.isEmpty()) {
            schema.put("additionalProperties", true);
            return schema;
        }
        ObjectNode properties = schema.putObject("properties");
        ArrayNode required = schema.putArray("required");
        for (JsonNode field : fields) {
            String name = text(field, "name");
            if (StrUtil.isBlank(name)) {
                continue;
            }
            ObjectNode property = properties.putObject(name);
            property.put("type", jsonType(text(field, "type")));
            if (field.hasNonNull("label")) {
                property.put("title", text(field, "label"));
            }
            JsonNode options = field.path("options");
            if (options.isArray() && !options.isEmpty()) {
                ArrayNode values = property.putArray("enum");
                for (JsonNode option : options) {
                    if (option.isValueNode()) {
                        values.add(option.asText());
                    } else if (option.hasNonNull("value")) {
                        values.add(text(option, "value"));
                    }
                }
            }
            if (field.path("required").asBoolean(false)) {
                required.add(name);
            }
        }
        if (required.isEmpty()) {
            schema.remove("required");
        }
        return schema;
    }

    private static String jsonType(String type) {
        if (type == null) {
            return "string";
        }
        return switch (type.toLowerCase()) {
            case "number", "integer", "boolean", "array", "object" -> type.toLowerCase();
            default -> "string";
        };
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

    private List<ObjectNode> toMessageNodes(List<AgUiRunInput.Message> messages) {
        List<ObjectNode> nodes = new ArrayList<>();
        if (messages == null) {
            return nodes;
        }
        for (AgUiRunInput.Message message : messages) {
            if (message == null) {
                continue;
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("id", StrUtil.blankToDefault(message.getId(), "msg-" + (++generatedId)));
            node.put("role", StrUtil.blankToDefault(message.getRole(), "user"));
            Object content = message.getContent();
            if (content instanceof String text) {
                node.put("content", text);
            } else {
                node.set("content", mapper.valueToTree(content));
            }
            nodes.add(node);
        }
        return nodes;
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        return node.get(field).asText();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StrUtil.isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }
}
