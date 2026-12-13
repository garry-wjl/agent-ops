package ink.garry.rd.agent.ws.adapter.open;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.adapter.common.SseKeepAlive;
import ink.garry.rd.agent.ws.adapter.security.ApiKeyAuthenticationFilter;
import ink.garry.rd.agent.ws.application.agentrunner.agui.AgUiEventFrame;
import ink.garry.rd.agent.ws.application.agentrunner.agui.AgUiInvokeService;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.util.WorkspaceContext;
import ink.garry.rd.agent.ws.infra.common.util.WorkspaceContextHolder;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * AG-UI 开放接口：{@code POST /api/v1/open/agents/command/agui/invoke}。
 * <p>
 * 请求体严格遵循 AG-UI {@code RunAgentInput}；响应为 AG-UI 事件 SSE。
 * 复用既有开放秘钥鉴权（秘钥归属决定 Agent）与 run 运行时，能力与
 * {@code /command/invoke} 一致；平台扩展（附件、HITL 等）见接口文档。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/open/agents")
@RequiredArgsConstructor
public class OpenAgUiController {

    private final AgUiInvokeService agUiInvokeService;
    private final ObjectMapper objectMapper;

    /**
     * AG-UI 流式调用。
     *
     * @param input AG-UI RunAgentInput
     * @param req   注入秘钥归属的请求
     * @return AG-UI 事件流（text/event-stream）
     */
    @PostMapping(value = "/command/agui/invoke", produces = {
            MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8",
            MediaType.APPLICATION_JSON_VALUE
    })
    public Flux<ServerSentEvent<String>> invoke(@RequestBody AgUiRunInput input, HttpServletRequest req) {
        String agentNum = authoritativeAgentNum(req);
        String workspaceNum = bindOpenWorkspace(req);
        Flux<ServerSentEvent<String>> events = agUiInvokeService.events(agentNum, workspaceNum, input)
                .map(this::toSse);
        return SseKeepAlive.withHeartbeat(events);
    }

    private ServerSentEvent<String> toSse(AgUiEventFrame frame) {
        try {
            ServerSentEvent.Builder<String> builder = ServerSentEvent.<String>builder()
                    .data(objectMapper.writeValueAsString(frame.event()));
            if (frame.id() != null && !frame.id().isBlank()) {
                builder.id(frame.id());
            }
            return builder.build();
        } catch (Exception ex) {
            log.error("[agui] serialize event failed", ex);
            return ServerSentEvent.<String>builder().data("{}").build();
        }
    }

    private String authoritativeAgentNum(HttpServletRequest req) {
        Object authoritative = req.getAttribute(ApiKeyAuthenticationFilter.ATTR_OPEN_AGENT_NUM);
        if (authoritative == null || String.valueOf(authoritative).isBlank()) {
            throw new BusinessException(BizCode.API_KEY_INVALID.getCode(), "秘钥缺少 Agent 归属");
        }
        return String.valueOf(authoritative);
    }

    private String bindOpenWorkspace(HttpServletRequest req) {
        Object ws = req.getAttribute(ApiKeyAuthenticationFilter.ATTR_OPEN_WORKSPACE_NUM);
        if (ws == null || String.valueOf(ws).isBlank()) {
            throw new BusinessException(BizCode.API_KEY_INVALID.getCode(), "秘钥缺少工作空间归属");
        }
        String workspaceNum = String.valueOf(ws);
        WorkspaceContextHolder.set(WorkspaceContext.builder()
                .workspaceNum(workspaceNum)
                .role("API")
                .member(true)
                .build());
        return workspaceNum;
    }
}
