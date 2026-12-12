package ink.garry.rd.agent.ws.application.agentrunner.agui;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agent.OpenAgentInvokeService;
import ink.garry.rd.agent.ws.application.agentrunner.InvokeContentNormalizer;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.StructuredReply;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunCoordinator;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;

/**
 * AG-UI 开放调用编排：会话映射 → 复用现有 run 运行时 → 翻译为 AG-UI 事件。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgUiInvokeService {

    private final ObjectMapper objectMapper;
    private final AgUiThreadService threadService;
    private final InvokeContentNormalizer invokeContentNormalizer;
    private final AgentRunCoordinator agentRunCoordinator;
    private final OpenAgentInvokeService openAgentInvokeService;
    private final AgentQueryService agentQueryService;

    /**
     * 执行一轮 AG-UI 调用。
     *
     * @param agentNum 目标 Agent（由开放秘钥归属确定）
     * @param input    AG-UI RunAgentInput
     * @return AG-UI 事件流
     */
    public Flux<AgUiEventFrame> events(String agentNum, AgUiRunInput input) {
        AgUiInputExtractor.Extracted extracted = AgUiInputExtractor.extract(input, objectMapper);
        AgentDTO agent = agentQueryService.loadAgentForDebug(agentNum, null);
        if (StructuredReply.enabled(agent)) {
            if (extracted.resume()) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "结构化输出接口不支持续传");
            }
            String sessionNum = threadService.resolveSession(agentNum, extracted.threadId(),
                    extracted.operatorId(), extracted.context(), true);
            return structured(agentNum, extracted, sessionNum, stateNode(input.getState()));
        }
        String sessionNum = threadService.resolveSession(agentNum, extracted.threadId(),
                extracted.operatorId(), extracted.context(), !extracted.resume());
        Flux<AgentRunStreamEvent> stream;
        if (extracted.resume()) {
            stream = agentRunCoordinator.invokeOrResume(true, extracted.lastEventId(), extracted.runId(),
                    agentNum, NormalizedInvokeContent.builder().text(null).build(), sessionNum,
                    extracted.operatorId(), null, "API", extracted.context());
        } else {
            NormalizedInvokeContent content = invokeContentNormalizer.normalize(
                    extracted.text(), extracted.attachments());
            stream = agentRunCoordinator.invokeOrResume(false, null, extracted.runId(), agentNum,
                    content, sessionNum, extracted.operatorId(), null, "API", extracted.context());
        }
        AgUiEventMapper mapper = new AgUiEventMapper(objectMapper, extracted.threadId(),
                stateNode(input.getState()), runIdHint(extracted));
        return stream
                .concatMap(event -> Flux.fromIterable(mapper.map(event))
                        .map(node -> new AgUiEventFrame(event.getId(), node)))
                .concatWith(Flux.defer(() -> Flux.fromIterable(mapper.finish())
                        .map(node -> new AgUiEventFrame(null, node))));
    }

    /**
     * 结构化输出 Agent：同步拿到 JSON 后以单条文本消息 + RUN_FINISHED.result 下发。
     */
    private Flux<AgUiEventFrame> structured(String agentNum, AgUiInputExtractor.Extracted extracted,
                                            String sessionNum, JsonNode inputState) {
        return Flux.defer(() -> {
            List<ObjectNode> out = new ArrayList<>();
            String fallbackRun = "RUN" + IdUtil.getSnowflakeNextIdStr();
            String threadId = StrUtil.blankToDefault(extracted.threadId(), sessionNum);
            try {
                StructuredInvokeVO vo = openAgentInvokeService.invokeJson(agentNum, extracted.text(),
                        extracted.attachments(), sessionNum, extracted.operatorId(), extracted.context());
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
}
