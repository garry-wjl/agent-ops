package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agent.OpenAgentInvokeService;
import ink.garry.rd.agent.ws.application.agentrunner.InvokeContentNormalizer;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunCoordinator;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import ink.garry.rd.agent.ws.application.attachment.command.AttachmentCommandService;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRespondParam;
import reactor.core.publisher.Flux;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AG-UI 编排单测：HITL 中断保存与 resume 恢复。
 */
class AgUiInvokeServiceTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private AgentQueryService agentQueryService;
    private AgUiThreadService threadService;
    private InvokeContentNormalizer normalizer;
    private AgentRunCoordinator coordinator;
    private UserInputHitlService hitlService;
    private AgUiInterruptStore interruptStore;
    private AgUiInvokeService service;

    @BeforeEach
    void setUp() {
        agentQueryService = mock(AgentQueryService.class);
        threadService = mock(AgUiThreadService.class);
        normalizer = mock(InvokeContentNormalizer.class);
        coordinator = mock(AgentRunCoordinator.class);
        hitlService = mock(UserInputHitlService.class);
        interruptStore = mock(AgUiInterruptStore.class);
        service = new AgUiInvokeService(mapper, threadService, normalizer, coordinator,
                mock(OpenAgentInvokeService.class), agentQueryService,
                mock(AttachmentCommandService.class), hitlService, interruptStore);
    }

    @Test
    void interruptStopsStreamAndSavesContext() {
        AgentDTO agent = AgentDTO.builder()
                .configSnapshot(AgentDTO.ConfigSnapshot.builder()
                        .enableStructuredOutput(false)
                        .build())
                .build();
        when(agentQueryService.loadAgentForDebug(eq("AGT1"), any())).thenReturn(agent);
        when(threadService.resolveSession(anyString(), any(), any(), any(), anyBoolean()))
                .thenReturn("SES1");
        when(normalizer.normalize(eq("hi"), any()))
                .thenReturn(NormalizedInvokeContent.builder().text("hi").build());
        when(coordinator.invokeOrResume(anyBoolean(), any(), any(), anyString(), any(), anyString(),
                anyString(), any(), anyString(), any())).thenReturn(Flux.just(
                ev(null, "run_started", "{\"runId\":\"R1\",\"sessionNum\":\"SES1\"}"),
                ev(null, "user_input.required",
                        "{\"requestId\":\"req1\",\"replyId\":\"rep1\",\"runId\":\"R1\","
                                + "\"sessionNum\":\"SES1\",\"form\":{\"title\":\"填写\"}}"),
                ev(null, "run_finished", "{\"runId\":\"R1\",\"status\":\"DONE\"}")));

        AgUiRunInput input = new AgUiRunInput();
        input.setThreadId("TH1");
        input.setMessages(List.of(message("m1", "user", "hi")));

        List<AgUiEventFrame> frames = service.events("AGT1", "WS1", input)
                .collectList().block();

        List<String> types = frames.stream().map(f -> f.event().get("type").asText()).toList();
        assertEquals("RUN_STARTED", types.get(0));
        assertEquals("RUN_FINISHED", types.get(types.size() - 1));
        assertEquals("interrupt",
                frames.get(frames.size() - 1).event().path("outcome").path("type").asText());
        // takeUntil 在中断事件后结束，run_finished 不应再下发
        assertEquals(1, types.stream().filter("RUN_FINISHED"::equals).count());
        verify(interruptStore).save(any(AgUiInterruptStore.InterruptContext.class));
    }

    @Test
    void resumeAnswersHitlAndContinuesRun() {
        when(interruptStore.get("req1")).thenReturn(new AgUiInterruptStore.InterruptContext(
                "TH1", "SES1", "R1", "R1:5", "req1", "rep1", false));
        when(coordinator.invokeOrResume(eq(true), eq("R1:5"), eq("R1"), eq("AGT1"), any(),
                eq("SES1"), anyString(), any(), eq("API"), any()))
                .thenReturn(Flux.just(ev(null, "run_finished", "{\"status\":\"DONE\"}")));

        AgUiRunInput input = new AgUiRunInput();
        input.setThreadId("TH1");
        AgUiRunInput.ResumeItem item = new AgUiRunInput.ResumeItem();
        item.setInterruptId("req1");
        item.setStatus("resolved");
        item.setPayload(java.util.Map.of("answer", "yes"));
        input.setResume(List.of(item));

        List<AgUiEventFrame> frames = service.events("AGT1", "WS1", input)
                .collectList().block();

        ArgumentCaptor<UserInputRespondParam> captor =
                ArgumentCaptor.forClass(UserInputRespondParam.class);
        verify(hitlService).respond(captor.capture());
        assertEquals("submit", captor.getValue().getAction());
        assertEquals("yes", captor.getValue().getValues().get("answer"));
        verify(interruptStore).markAnswered("req1");
        List<String> types = frames.stream().map(f -> f.event().get("type").asText()).toList();
        assertEquals("RUN_STARTED", types.get(0));
        assertEquals("RUN_FINISHED", types.get(types.size() - 1));
    }

    @Test
    void resumeWithUnknownInterruptFails() {
        when(interruptStore.get("missing")).thenReturn(null);
        AgUiRunInput input = new AgUiRunInput();
        input.setThreadId("TH1");
        AgUiRunInput.ResumeItem item = new AgUiRunInput.ResumeItem();
        item.setInterruptId("missing");
        item.setStatus("resolved");
        input.setResume(List.of(item));

        assertThrows(RuntimeException.class, () -> service.events("AGT1", "WS1", input));
        verify(hitlService, never()).respond(any());
    }

    @Test
    void consoleEventsUsesJwtOperatorAndKeepsStreamOverHitl() {
        AgentDTO agent = AgentDTO.builder()
                .configSnapshot(AgentDTO.ConfigSnapshot.builder()
                        .enableStructuredOutput(false)
                        .build())
                .build();
        when(agentQueryService.loadAgentForDebug(eq("AGT1"), eq("DRAFT"))).thenReturn(agent);
        when(normalizer.normalize(eq("hi"), any()))
                .thenReturn(NormalizedInvokeContent.builder().text("hi").build());
        when(coordinator.invokeOrResume(anyBoolean(), any(), any(), eq("AGT1"), any(), any(),
                anyString(), any(), anyString(), any())).thenReturn(Flux.just(
                ev(null, "run_started", "{\"runId\":\"R1\",\"sessionNum\":\"SES1\"}"),
                ev(null, "user_input.required",
                        "{\"requestId\":\"req1\",\"replyId\":\"rep1\",\"runId\":\"R1\","
                                + "\"sessionNum\":\"SES1\",\"form\":{\"title\":\"填写\"}}"),
                ev(null, "user_input.accepted", "{\"requestId\":\"req1\"}"),
                ev(null, "run_finished", "{\"runId\":\"R1\",\"status\":\"DONE\"}")));

        AgUiRunInput input = new AgUiRunInput();
        input.setThreadId("SES1");
        input.setMessages(List.of(message("m1", "user", "hi")));
        input.getForwardedProps().put("operatorId", "spoofed");

        List<AgUiEventFrame> frames = service.consoleEvents("AGT1", "U1", "DRAFT", input)
                .collectList().block();

        ArgumentCaptor<String> operator = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> version = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> origin = ArgumentCaptor.forClass(String.class);
        verify(coordinator).invokeOrResume(eq(false), any(), any(), eq("AGT1"), any(),
                eq("SES1"), operator.capture(), version.capture(), origin.capture(), any());
        assertEquals("U1", operator.getValue());
        assertEquals("DRAFT", version.getValue());
        assertEquals("DEBUG_CONSOLE", origin.getValue());
        // 调试台会话直达，不落 agui:thread 映射
        verify(threadService, never()).resolveSession(anyString(), any(), any(), any(), anyBoolean());

        List<String> types = frames.stream().map(f -> f.event().get("type").asText()).toList();
        assertEquals("RUN_STARTED", types.get(0));
        assertEquals(1, types.stream().filter("RUN_FINISHED"::equals).count());
        ObjectNode last = frames.get(frames.size() - 1).event();
        assertEquals("RUN_FINISHED", last.get("type").asText());
        assertEquals("success", last.path("outcome").path("type").asText());
        assertTrue(types.contains("CUSTOM"));
    }

    private static AgUiRunInput.Message message(String id, String role, String content) {
        AgUiRunInput.Message message = new AgUiRunInput.Message();
        message.setId(id);
        message.setRole(role);
        message.setContent(content);
        return message;
    }

    private static AgentRunStreamEvent ev(String unused, String name, String data) {
        return AgentRunStreamEvent.builder().event(name).data(data).build();
    }
}
