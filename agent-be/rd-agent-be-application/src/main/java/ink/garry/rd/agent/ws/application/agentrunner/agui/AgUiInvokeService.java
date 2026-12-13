package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agent.OpenAgentInvokeService;
import ink.garry.rd.agent.ws.application.agentrunner.InvokeContentNormalizer;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.StructuredReply;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunCoordinator;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import ink.garry.rd.agent.ws.application.attachment.command.AttachmentCommandService;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRespondParam;
import ink.garry.rd.agent.ws.client.attachment.AttachmentRefParam;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.util.WorkspaceContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * AG-UI 开放调用编排：会话映射 → 复用现有 run 运行时 → 翻译为 AG-UI 事件。
 * <p>
 * 额外补齐：内联多模态附件（服务端上传 OSS）、HITL interrupt/resume、
 * STATE_DELTA/MESSAGES_SNAPSHOT/子 Agent 事件（由翻译层产出）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgUiInvokeService {

    private static final String INTERRUPT_EVENT = "user_input.required";

    private final ObjectMapper objectMapper;
    private final AgUiThreadService threadService;
    private final InvokeContentNormalizer invokeContentNormalizer;
    private final AgentRunCoordinator agentRunCoordinator;
    private final OpenAgentInvokeService openAgentInvokeService;
    private final AgentQueryService agentQueryService;
    private final AttachmentCommandService attachmentCommandService;
    private final UserInputHitlService userInputHitlService;
    private final AgUiInterruptStore interruptStore;

    /**
     * 执行一轮 AG-UI 调用。
     *
     * @param agentNum    目标 Agent（由开放秘钥归属确定）
     * @param workspaceNum 秘钥归属工作空间
     * @param input       AG-UI RunAgentInput
     * @return AG-UI 事件流
     */
    public Flux<AgUiEventFrame> events(String agentNum, String workspaceNum, AgUiRunInput input) {
        return run(agentNum, workspaceNum, null, null, "API", false, false, input);
    }

    /**
     * 调试台调用：JWT 内部鉴权，操作人取登录用户，会话直达（不建 thread 映射），
     * HITL 中断保持同一 SSE 连接，表单回传走既有 {@code /debug-console/user-input/respond}。
     *
     * @param agentNum      被调试 Agent
     * @param operatorId    当前登录用户
     * @param targetVersion 调试目标版本（在线 / DRAFT / 历史版本），可空
     * @param input         AG-UI RunAgentInput
     * @return AG-UI 事件流
     */
    public Flux<AgUiEventFrame> consoleEvents(String agentNum, String operatorId,
                                              String targetVersion, AgUiRunInput input) {
        return run(agentNum, null, operatorId, targetVersion, "DEBUG_CONSOLE", true, true, input);
    }

    private Flux<AgUiEventFrame> run(String agentNum, String workspaceNum, String operatorOverride,
                                     String targetVersion, String origin,
                                     boolean keepStreamOnInterrupt, boolean directSession,
                                     AgUiRunInput input) {
        AgUiInputExtractor.Extracted extracted = AgUiInputExtractor.extract(input, objectMapper);
        if (StrUtil.isNotBlank(operatorOverride)) {
            extracted = withOperator(extracted, operatorOverride);
        }
        List<AttachmentRefParam> attachments = uploadInline(agentNum, workspaceNum, extracted);

        if (!extracted.resumeItems().isEmpty()) {
            return resumeFromInterrupt(agentNum, input, extracted, keepStreamOnInterrupt);
        }

        AgentDTO agent = agentQueryService.loadAgentForDebug(agentNum, targetVersion);
        if (StructuredReply.enabled(agent)) {
            if (extracted.resume()) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "结构化输出接口不支持续传");
            }
            String sessionNum = directSession
                    ? StrUtil.trimToNull(extracted.threadId())
                    : threadService.resolveSession(agentNum, extracted.threadId(),
                            extracted.operatorId(), extracted.context(), true);
            return structured(agentNum, extracted, attachments, sessionNum, stateNode(input.getState()));
        }

        String sessionNum = directSession
                ? StrUtil.trimToNull(extracted.threadId())
                : threadService.resolveSession(agentNum, extracted.threadId(),
                        extracted.operatorId(), extracted.context(), !extracted.resume());
        Flux<AgentRunStreamEvent> stream;
        if (extracted.resume()) {
            stream = agentRunCoordinator.invokeOrResume(true, extracted.lastEventId(), extracted.runId(),
                    agentNum, NormalizedInvokeContent.builder().text(null).build(), sessionNum,
                    extracted.operatorId(), targetVersion, origin, extracted.context());
        } else {
            NormalizedInvokeContent content = invokeContentNormalizer.normalize(
                    extracted.text(), attachments);
            stream = agentRunCoordinator.invokeOrResume(false, null, extracted.runId(), agentNum,
                    content, sessionNum, extracted.operatorId(), targetVersion, origin, extracted.context());
        }
        return mapRun(input, extracted, sessionNum, runIdHint(extracted), stream, extracted.resume(),
                keepStreamOnInterrupt);
    }

    private static AgUiInputExtractor.Extracted withOperator(AgUiInputExtractor.Extracted extracted,
                                                             String operatorId) {
        return new AgUiInputExtractor.Extracted(extracted.threadId(), extracted.runId(),
                extracted.text(), extracted.attachments(), extracted.inlineAttachments(),
                extracted.context(), extracted.resumeItems(), extracted.resume(),
                extracted.lastEventId(), operatorId);
    }

    private List<AttachmentRefParam> uploadInline(String agentNum, String workspaceNum,
                                                  AgUiInputExtractor.Extracted extracted) {
        List<AttachmentRefParam> out = new ArrayList<>(extracted.attachments());
        if (out.isEmpty() && extracted.inlineAttachments().isEmpty()) {
            return out;
        }
        String ws = StrUtil.blankToDefault(workspaceNum,
                WorkspaceContextHolder.currentWorkspaceNum());
        for (AgUiInputExtractor.InlineAttachment inline : extracted.inlineAttachments()) {
            byte[] bytes;
            try {
                String base64 = inline.dataBase64();
                int comma = base64.indexOf(',');
                if (base64.startsWith("data:") && comma > 0) {
                    base64 = base64.substring(comma + 1);
                }
                bytes = Base64.getDecoder().decode(base64);
            } catch (IllegalArgumentException ex) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "内联附件 base64 非法: " + inline.name());
            }
            out.add(attachmentCommandService.uploadInline(ws, agentNum,
                    inline.name(), inline.mimeType(), bytes, extracted.operatorId()));
        }
        return out;
    }

    private Flux<AgUiEventFrame> resumeFromInterrupt(String agentNum, AgUiRunInput input,
                                                     AgUiInputExtractor.Extracted extracted,
                                                     boolean keepStreamOnInterrupt) {
        List<AgUiInterruptStore.InterruptContext> contexts = new ArrayList<>();
        for (AgUiRunInput.ResumeItem item : extracted.resumeItems()) {
            if (item == null || StrUtil.isBlank(item.getInterruptId())) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "resume.interruptId 不能为空");
            }
            AgUiInterruptStore.InterruptContext context = interruptStore.get(item.getInterruptId());
            if (context == null) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "中断已失效或不存在: " + item.getInterruptId());
            }
            if (StrUtil.isNotBlank(extracted.threadId()) && StrUtil.isNotBlank(context.getThreadId())
                    && !extracted.threadId().equals(context.getThreadId())) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "resume 必须使用同一 threadId");
            }
            contexts.add(context);
            if (!context.isAnswered()) {
                respondInterrupt(context, item);
                interruptStore.markAnswered(context.getRequestId());
            }
        }
        AgUiInterruptStore.InterruptContext context = contexts.get(0);
        for (AgUiInterruptStore.InterruptContext item : contexts) {
            if (!StrUtil.equals(item.getRunId(), context.getRunId())) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "一次只能恢复同一轮的中断");
            }
        }
        Flux<AgentRunStreamEvent> stream = agentRunCoordinator.invokeOrResume(true,
                context.getLastEventId(), context.getRunId(), agentNum,
                NormalizedInvokeContent.builder().text(null).build(), context.getSessionNum(),
                extracted.operatorId(), null, "API", extracted.context());
        return mapRun(input, extracted, context.getSessionNum(), context.getRunId(), stream, true,
                keepStreamOnInterrupt);
    }

    private void respondInterrupt(AgUiInterruptStore.InterruptContext context,
                                  AgUiRunInput.ResumeItem item) {
        boolean cancelled = "cancelled".equalsIgnoreCase(item.getStatus());
        if (!cancelled && !"resolved".equalsIgnoreCase(item.getStatus())) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "resume.status 须为 resolved 或 cancelled");
        }
        UserInputRespondParam param = new UserInputRespondParam();
        param.setRequestId(context.getRequestId());
        param.setSessionNum(context.getSessionNum());
        param.setRunId(context.getRunId());
        param.setReplyId(context.getReplyId());
        param.setAction(cancelled ? "cancel" : "submit");
        param.setValues(cancelled ? Map.of() : asMap(item.getPayload()));
        userInputHitlService.respond(param);
    }

    private Map<String, Object> asMap(Object payload) {
        if (payload == null) {
            return Map.of();
        }
        if (payload instanceof Map<?, ?> map) {
            Map<String, Object> values = new java.util.LinkedHashMap<>();
            map.forEach((k, v) -> values.put(String.valueOf(k), v));
            return values;
        }
        return objectMapper.convertValue(payload, new TypeReference<Map<String, Object>>() {
        });
    }

    private Flux<AgUiEventFrame> mapRun(AgUiRunInput input, AgUiInputExtractor.Extracted extracted,
                                        String sessionNum, String runIdHint,
                                        Flux<AgentRunStreamEvent> stream, boolean resumeMode,
                                        boolean keepStreamOnInterrupt) {
        AgUiEventMapper mapper = new AgUiEventMapper(objectMapper, extracted.threadId(),
                stateNode(input.getState()), runIdHint, input.getMessages(), keepStreamOnInterrupt);
        Flux<AgUiEventFrame> body = stream
                .takeUntil(event -> !keepStreamOnInterrupt && INTERRUPT_EVENT.equals(event.getEvent()))
                .concatMap(event -> {
                    if (INTERRUPT_EVENT.equals(event.getEvent())) {
                        saveInterrupt(extracted, sessionNum, runIdHint, event);
                    }
                    return Flux.fromIterable(mapper.map(event))
                            .map(node -> new AgUiEventFrame(event.getId(), node));
                })
                .concatWith(Flux.defer(() -> Flux.fromIterable(mapper.finish())
                        .map(node -> new AgUiEventFrame(null, node))));
        if (!resumeMode) {
            return body;
        }
        return Flux.concat(
                Flux.fromIterable(mapper.start())
                        .map(node -> new AgUiEventFrame(null, node)),
                body);
    }

    private void saveInterrupt(AgUiInputExtractor.Extracted extracted, String sessionNum,
                               String runIdHint, AgentRunStreamEvent event) {
        JsonNode data = parse(event.getData());
        String requestId = firstNonBlank(text(data, "requestId"), text(data, "replyId"));
        if (StrUtil.isBlank(requestId)) {
            return;
        }
        String runId = firstNonBlank(text(data, "runId"), runIdHint);
        AgUiInterruptStore.InterruptContext context = new AgUiInterruptStore.InterruptContext(
                StrUtil.blankToDefault(extracted.threadId(), sessionNum),
                firstNonBlank(text(data, "sessionNum"), sessionNum),
                runId,
                event.getId(),
                requestId,
                text(data, "replyId"),
                false);
        interruptStore.save(context);
    }

    private Flux<AgUiEventFrame> structured(String agentNum, AgUiInputExtractor.Extracted extracted,
                                            List<AttachmentRefParam> attachments,
                                            String sessionNum, JsonNode inputState) {
        return Flux.defer(() -> {
            List<ObjectNode> out = new ArrayList<>();
            String fallbackRun = "RUN" + IdUtil.getSnowflakeNextIdStr();
            String threadId = StrUtil.blankToDefault(extracted.threadId(), sessionNum);
            try {
                StructuredInvokeVO vo = openAgentInvokeService.invokeJson(agentNum, extracted.text(),
                        attachments, sessionNum, extracted.operatorId(), extracted.context());
                String runId = StrUtil.blankToDefault(vo.getRunId(), fallbackRun);
                String resolvedThread = StrUtil.blankToDefault(extracted.threadId(), vo.getSessionNum());
                out.add(base("RUN_STARTED").put("threadId", resolvedThread).put("runId", runId));
                if (inputState != null && !inputState.isNull()) {
                    ObjectNode snapshot = base("STATE_SNAPSHOT");
                    snapshot.set("snapshot", inputState);
                    out.add(snapshot);
                }
                String messageId = "msg-" + runId;
                String json = objectMapper.valueToTree(
                        vo.getJson() == null ? java.util.Map.of() : vo.getJson()).toString();
                out.add(base("TEXT_MESSAGE_START").put("messageId", messageId).put("role", "assistant"));
                out.add(base("TEXT_MESSAGE_CONTENT").put("messageId", messageId).put("delta", json));
                out.add(base("TEXT_MESSAGE_END").put("messageId", messageId));
                ObjectNode finished = base("RUN_FINISHED").put("threadId", resolvedThread).put("runId", runId);
                finished.putObject("outcome").put("type", "success");
                if (vo.getJson() != null) {
                    finished.set("result", objectMapper.valueToTree(vo.getJson()));
                }
                if (vo.getUsage() != null) {
                    finished.putObject("metadata").set("usage", objectMapper.valueToTree(vo.getUsage()));
                }
                out.add(finished);
            } catch (RuntimeException ex) {
                log.warn("[agui] structured invoke failed agent={}: {}", agentNum, ex.getMessage());
                out.add(base("RUN_STARTED").put("threadId", threadId).put("runId", fallbackRun));
                out.add(base("RUN_ERROR")
                        .put("message", StrUtil.blankToDefault(ex.getMessage(), "run failed"))
                        .put("code", "RUN_FAILED"));
            }
            return Flux.fromIterable(out).map(node -> new AgUiEventFrame(null, node));
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private ObjectNode base(String type) {
        return objectMapper.createObjectNode().put("type", type).put("timestamp", System.currentTimeMillis());
    }

    private JsonNode stateNode(Object state) {
        return state == null ? null : objectMapper.valueToTree(state);
    }

    private String runIdHint(AgUiInputExtractor.Extracted extracted) {
        if (StrUtil.isNotBlank(extracted.runId())) {
            return extracted.runId();
        }
        String lastEventId = extracted.lastEventId();
        if (StrUtil.isNotBlank(lastEventId) && lastEventId.contains(":")) {
            return lastEventId.substring(0, lastEventId.indexOf(':'));
        }
        return null;
    }

    private JsonNode parse(String raw) {
        if (StrUtil.isBlank(raw)) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    private static String text(JsonNode node, String field) {
        return node == null || !node.hasNonNull(field) ? null : node.get(field).asText();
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
