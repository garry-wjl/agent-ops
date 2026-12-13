package ink.garry.rd.agent.ws.adapter.debugconsole;

import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.adapter.common.SseKeepAlive;
import ink.garry.rd.agent.ws.adapter.config.BaseController;
import ink.garry.rd.agent.ws.application.agentrunner.agui.AgUiEventFrame;
import ink.garry.rd.agent.ws.application.agentrunner.agui.AgUiInvokeService;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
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

import java.util.Map;

/**
 * 调试台 AG-UI 调用：{@code POST /api/v1/debug-console/agui/invoke}。
 * <p>
 * 与开放接口 {@code /open/agents/command/agui/invoke} 共用 AG-UI 事件协议，但走
 * Cookie JWT + {@code X-Workspace-Num} 内部鉴权：Agent/版本由
 * {@code forwardedProps.agentNum / targetVersion} 指定，操作人取当前登录用户，
 * 会话直达（threadId 即 sessionNum），HITL 中断保持同一 SSE 连接等待表单回传。
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/debug-console")
@RequiredArgsConstructor
public class DebugAgUiController extends BaseController {

    private final AgUiInvokeService agUiInvokeService;
    private final ObjectMapper objectMapper;

    /**
     * AG-UI 流式调用（内部鉴权）。
     *
     * @param input AG-UI RunAgentInput；平台扩展见 forwardedProps
     * @param req   用于读取 Last-Event-ID
     * @return AG-UI 事件流（text/event-stream）
     */
    @PostMapping(value = "/agui/invoke", produces = {
            MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8",
            MediaType.APPLICATION_JSON_VALUE
    })
    public Flux<ServerSentEvent<String>> invoke(@RequestBody AgUiRunInput input,
                                                HttpServletRequest req) {
        String agentNum = forwardedString(input, "agentNum");
        if (StrUtil.isBlank(agentNum)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "forwardedProps.agentNum 不能为空");
        }
        mergeLastEventId(input, req.getHeader("Last-Event-ID"));
        String targetVersion = forwardedString(input, "targetVersion");
        Flux<ServerSentEvent<String>> events = agUiInvokeService
                .consoleEvents(agentNum, getCurrentUserId(), targetVersion, input)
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
            log.error("[agui] serialize debug event failed", ex);
            return ServerSentEvent.<String>builder().data("{}").build();
        }
    }

    /** Last-Event-ID 头与 forwardedProps.lastEventId 等价，头优先补齐。 */
    private static void mergeLastEventId(AgUiRunInput input, String headerLastEventId) {
        if (StrUtil.isBlank(headerLastEventId)) {
            return;
        }
        Map<String, Object> forwarded = input.getForwardedProps();
        if (forwarded == null) {
            forwarded = new java.util.LinkedHashMap<>();
            input.setForwardedProps(forwarded);
        }
        Object body = forwarded.get("lastEventId");
        if (body == null || StrUtil.isBlank(String.valueOf(body))) {
            forwarded.put("lastEventId", headerLastEventId.trim());
        }
    }

    private static String forwardedString(AgUiRunInput input, String key) {
        Map<String, Object> forwarded = input == null ? null : input.getForwardedProps();
        if (forwarded == null) {
            return null;
        }
        Object value = forwarded.get(key);
        return value == null ? null : String.valueOf(value).trim();
    }
}
