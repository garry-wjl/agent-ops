package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.client.agentrunner.AgentPlanEvent;
import ink.garry.rd.agent.ws.client.agentrunner.AgentUsageEvent;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * ACP 行协议 → AgentScope 帧。
 * <p>
 * 与现有 OpenCode 通道保持同形：增量帧 isLast=false，每个 step 结束时补一条 isLast=true 的
 * 聚合快照，保证调试台分段累积器与历史落库行为一致。
 * <p>
 * 本类不感知具体引擎，只认行前缀；引擎私有 _meta 原样挂在 metadata 上，不做语义解析。
 */
public class AcpFrameTranslator {

    /** 增量帧标记：分段累积器据此判定"同一段落内追加" */
    public static final String META_INCREMENTAL = "agentops.incremental";
    /** 引擎标记：仅用于归因，不参与渲染判定 */
    public static final String META_ENGINE = "agentops.engine";
    /** 子 Agent 归属：child session 编号（来自 ACP {@code _meta.opencode/child-session}） */
    public static final String META_SUBAGENT_SESSION = "agentops.subagent.sessionId";
    /** 子 Agent 归属：父 session 编号 */
    public static final String META_SUBAGENT_PARENT = "agentops.subagent.parentSessionId";
    private static final String ENGINE_ACP = "acp";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String messageId = "acp-" + UUID.randomUUID().toString().replace("-", "");
    private final String agentName;
    private final StringBuilder text = new StringBuilder();
    private final StringBuilder thinking = new StringBuilder();
    private final List<ContentBlock> blocks = new ArrayList<>();
    private final Set<String> toolSeen = new LinkedHashSet<>();
    /** 工具调用编号 → 工具名，完成帧通常不带 title，用它补齐 */
    private final Map<String, String> toolNames = new HashMap<>();
    private final Set<String> toolResultSeen = new LinkedHashSet<>();
    /** 本轮用量原始 JSON，来自 END 帧；空表示引擎未上报 */
    private String rawUsage;

    /** 运行编号，用于计划/用量事件归因 */
    private final String runId;
    /** 会话编号，用于计划/用量事件归因 */
    private final String sessionId;

    /**
     * @param agentName Agent 名称，可空
     */
    public AcpFrameTranslator(String agentName) {
        this(agentName, null, null);
    }

    /**
     * @param agentName Agent 名称，可空
     * @param runId     运行编号，可空
     * @param sessionId 会话编号，可空
     */
    public AcpFrameTranslator(String agentName, String runId, String sessionId) {
        this.agentName = agentName;
        this.runId = runId;
        this.sessionId = sessionId;
    }

    /**
     * 处理一行桥输出。
     *
     * @param line 形如 FRAME\tM\t{...} / END\t{...} / ERR\t{...}
     * @return 需要下发的帧；可能为空
     */
    public List<AgentInvokeFrame> onLine(String line) {
        if (line == null || line.isBlank()) {
            return List.of();
        }
        String[] parts = line.split("\t", 3);
        String head = parts[0];
        if ("END".equals(head) && parts.length >= 2) {
            // END 载荷形如 {stopReason, usage}，这里只保留 usage 供结果帧使用
            rawUsage = extractUsage(parts[1]);
            return List.of();
        }
        if ("FRAME".equals(head) && parts.length >= 2) {
            String kind = parts[1];
            String payload = parts.length > 2 ? parts[2] : "{}";
            switch (kind) {
                case "M":
                    return onText(payload, false);
                case "T":
                    return onText(payload, true);
                case "C":
                    return onTool(payload);
                case "Q":
                    return List.of();
                case "P":
                    return onPlan(payload);
                case "U":
                    return onUsage(payload);
                default:
                    return List.of();
            }
        }
        return List.of();
    }

    /**
     * 本轮结束：补发聚合快照与最终结果。
     *
     * @return 需要下发的帧
     */
    public List<AgentInvokeFrame> onEnd() {
        ChatUsage usage = OpenCodeAgentEngine.parseUsage(rawUsage);
        List<AgentInvokeFrame> frames = new ArrayList<>();
        if (!blocks.isEmpty()) {
            Msg.Builder snapshot = Msg.builder()
                    .id(messageId)
                    .role(MsgRole.ASSISTANT)
                    .content(new ArrayList<>(blocks))
                    .metadata(metadata());
            if (agentName != null && !agentName.isBlank()) {
                snapshot.name(agentName);
            }
            // 对齐默认引擎：REASONING 末帧携带本轮用量，客户端逐帧读取或按帧累加都能拿到 token
            if (usage != null) {
                snapshot.usage(usage);
            }
            frames.add(AgentInvokeFrame.agent(new Event(EventType.REASONING, snapshot.build(), true)));
        }
        Msg.Builder result = Msg.builder()
                .id(messageId)
                .role(MsgRole.ASSISTANT)
                .textContent(text.toString());
        if (agentName != null && !agentName.isBlank()) {
            result.name(agentName);
        }
        if (usage != null) {
            // 同时写 Msg.usage，保证对外 SSE / 开放接口能直接读到 message.usage
            result.usage(usage);
            Map<String, Object> meta = new HashMap<>(metadata());
            meta.put(MessageMetadataKeys.CHAT_USAGE, usage);
            result.metadata(meta);
        }
        frames.add(AgentInvokeFrame.agent(new Event(EventType.AGENT_RESULT, result.build(), true)));
        return frames;
    }

    /**
     * @return 本轮累积的正文
     */
    public String text() {
        return text.toString();
    }

    private List<AgentInvokeFrame> onText(String payload, boolean thought) {
        String delta = readString(payload, "text");
        if (delta.isEmpty()) {
            return List.of();
        }
        Map<String, Object> subMeta = subagentMetadata(payload);
        boolean child = !subMeta.isEmpty();
        ContentBlock block = thought
                ? ThinkingBlock.builder().thinking(delta).build()
                : TextBlock.builder().text(delta).build();
        if (!child) {
            // 子 Agent 文本不并入父 Agent 的聚合结果，只作为独立事件归属下发
            blocks.add(block);
            if (thought) {
                thinking.append(delta);
            } else {
                text.append(delta);
            }
        }
        Msg.Builder live = Msg.builder()
                .id(child ? childMessageId(payload, subMeta) : messageId)
                .role(MsgRole.ASSISTANT)
                .content(List.of(block))
                .metadata(metadata(subMeta));
        if (agentName != null && !agentName.isBlank()) {
            live.name(agentName);
        }
        return List.of(AgentInvokeFrame.agent(new Event(EventType.REASONING, live.build(), false)));
    }

    @SuppressWarnings("unchecked")
    private List<AgentInvokeFrame> onTool(String payload) {
        Map<String, Object> update;
        try {
            update = objectMapper.readValue(payload, Map.class);
        } catch (Exception ex) {
            return List.of();
        }
        String callId = String.valueOf(update.getOrDefault("toolCallId", ""));
        if (callId.isBlank()) {
            return List.of();
        }
        Map<String, Object> subMeta = subagentMetadata(payload);
        boolean child = !subMeta.isEmpty();
        String status = String.valueOf(update.getOrDefault("status", ""));
        if ("completed".equals(status) || "failed".equals(status)) {
            if (!toolResultSeen.add(callId)) {
                return List.of();
            }
            String output = readString(payload, "rawOutput");
            if (output.isEmpty()) {
                output = contentText(update);
            }
            String title = readString(payload, "title");
            ToolResultBlock result = ToolResultBlock.builder()
                    .id(callId)
                    .name(title.isEmpty() ? toolNames.getOrDefault(callId, "") : title)
                    .output(output.isEmpty() ? List.of() : List.of(TextBlock.builder().text(output).build()))
                    .state("failed".equals(status) ? ToolResultState.ERROR : ToolResultState.SUCCESS)
                    .build();
            Msg msg = Msg.builder()
                    .id(child ? childMessageId(payload, subMeta) : messageId)
                    .role(MsgRole.TOOL)
                    .content(List.<ContentBlock>of(result))
                    .metadata(metadata(subMeta))
                    .build();
            return List.of(AgentInvokeFrame.agent(new Event(EventType.TOOL_RESULT, msg, true)));
        }
        if (!toolSeen.add(callId)) {
            return List.of();
        }
        Object rawInput = update.get("rawInput");
        String toolTitle = readString(payload, "title");
        if (!toolTitle.isEmpty()) {
            toolNames.put(callId, toolTitle);
        }
        ToolUseBlock block = ToolUseBlock.builder()
                .id(callId)
                .name(toolTitle)
                .input(rawInput instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of())
                .build();
        if (!child) {
            blocks.add(block);
        }
        Msg.Builder live = Msg.builder()
                .id(child ? childMessageId(payload, subMeta) : messageId)
                .role(MsgRole.ASSISTANT)
                .content(List.<ContentBlock>of(block))
                .metadata(metadata(subMeta));
        if (agentName != null && !agentName.isBlank()) {
            live.name(agentName);
        }
        return List.of(AgentInvokeFrame.agent(new Event(EventType.REASONING, live.build(), false)));
    }

    /**
     * 从 END 载荷中取出 usage 对象。
     *
     * @param payload END 帧 JSON
     * @return usage 的 JSON 文本；缺失或解析失败返回 {@code null}
     */
    private String extractUsage(String payload) {
        try {
            Map<?, ?> map = objectMapper.readValue(payload, Map.class);
            Object usage = map.get("usage");
            return usage == null ? null : objectMapper.writeValueAsString(usage);
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 计划帧：ACP {@code plan} / {@code plan_update} → {@code agent.plan}。
     */
    @SuppressWarnings("unchecked")
    private List<AgentInvokeFrame> onPlan(String payload) {
        try {
            Map<String, Object> update = objectMapper.readValue(payload, Map.class);
            Object entries = update.get("entries");
            List<AgentPlanEvent.Step> steps = new ArrayList<>();
            if (entries instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> map) {
                        steps.add(AgentPlanEvent.Step.builder()
                                .title(String.valueOf(map.get("content")))
                                .status(String.valueOf(map.get("status") == null ? "pending" : map.get("status")))
                                .build());
                    }
                }
            }
            return List.of(AgentInvokeFrame.plan(AgentPlanEvent.builder()
                    .runId(runId).sessionId(sessionId).steps(steps).build()));
        } catch (Exception ex) {
            return List.of();
        }
    }

    /**
     * 用量帧：ACP {@code usage_update} → {@code agent.usage}。
     */
    @SuppressWarnings("unchecked")
    private List<AgentInvokeFrame> onUsage(String payload) {
        try {
            Map<String, Object> update = objectMapper.readValue(payload, Map.class);
            Object used = update.get("used");
            Object size = update.get("size");
            String cost = null;
            Object costNode = update.get("cost");
            if (costNode instanceof Map<?, ?> map) {
                Object amount = map.get("amount");
                Object currency = map.get("currency");
                if (amount != null) {
                    cost = amount + (currency == null ? "" : " " + currency);
                }
            }
            return List.of(AgentInvokeFrame.usage(AgentUsageEvent.builder()
                    .runId(runId).sessionId(sessionId)
                    .used(used instanceof Number n ? n.intValue() : null)
                    .size(size instanceof Number n ? n.intValue() : null)
                    .cost(cost)
                    .build()));
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String readString(String payload, String key) {
        try {
            Map<?, ?> map = objectMapper.readValue(payload, Map.class);
            Object value = map.get(key);
            return value == null ? "" : String.valueOf(value);
        } catch (Exception ex) {
            return "";
        }
    }

    /** 从 ACP update 的 {@code _meta.opencode/child-session} 提取子 Agent 归属。 */
    private Map<String, Object> subagentMetadata(String payload) {
        Map<String, Object> out = new HashMap<>();
        try {
            Map<?, ?> map = objectMapper.readValue(payload, Map.class);
            Object raw = map.get("_meta");
            if (raw instanceof Map<?, ?> meta) {
                Object child = meta.get("opencode/child-session");
                if (child instanceof Map<?, ?> session) {
                    if (session.get("id") != null) {
                        out.put(META_SUBAGENT_SESSION, String.valueOf(session.get("id")));
                    }
                    if (session.get("parentID") != null) {
                        out.put(META_SUBAGENT_PARENT, String.valueOf(session.get("parentID")));
                    }
                }
            }
        } catch (Exception ignored) {
            // 无 _meta 或格式异常：按父会话事件处理
        }
        return out;
    }

    /** 子 Agent 事件使用独立 messageId，避免与父 Agent 文本合并。 */
    private String childMessageId(String payload, Map<String, Object> subMeta) {
        String childMessage = readString(payload, "messageId");
        if (!childMessage.isBlank()) {
            return childMessage;
        }
        return messageId + ":child:" + subMeta.get(META_SUBAGENT_SESSION);
    }

    /** 兼容 ACP tool_call_update 的 content[] 结果结构。 */
    private static String contentText(Map<?, ?> update) {
        Object content = update.get("content");
        if (!(content instanceof List<?> list)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map && map.get("content") instanceof Map<?, ?> inner
                    && inner.get("text") != null) {
                sb.append(inner.get("text"));
            }
        }
        return sb.toString();
    }

    private static Map<String, Object> metadata(Map<String, Object> extra) {
        Map<String, Object> meta = new HashMap<>(metadata());
        if (extra != null && !extra.isEmpty()) {
            meta.putAll(extra);
        }
        return meta;
    }

    private static Map<String, Object> metadata() {
        return Map.of(META_INCREMENTAL, "true", META_ENGINE, ENGINE_ACP);
    }
}
