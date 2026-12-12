package ink.garry.rd.agent.ws.application.agentrunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agent.StructuredOutputRules;
import ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel;
import ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannelResolver;
import ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeAgentEngine;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunEventStore;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStatus;
import ink.garry.rd.agent.ws.application.session.SessionCommandService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.InputType;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

/**
 * OpenCode 结构化调用必须自己收尾 run，否则同会话下一次调用会被判「已有进行中的调用」。
 */
class AgentRunnerOpenCodeRunFinalizeTest {

    private final AgentQueryService agentQueryService = mock(AgentQueryService.class);
    private final SessionCommandService sessionCommandService = mock(SessionCommandService.class);
    private final AgentMsgFactory agentMsgFactory = mock(AgentMsgFactory.class);
    private final AgentRunEventStore eventStore = mock(AgentRunEventStore.class);
    private final OpenCodeAgentEngine openCodeAgentEngine = mock(OpenCodeAgentEngine.class);
    private final EngineRunChannelResolver engineRunChannelResolver = mock(EngineRunChannelResolver.class);

    @Test
    void completeTrackedRun_doneOnlyWhenCompletedWithResult() {
        AgentRunEventStore store = mock(AgentRunEventStore.class);
        AtomicReference<StructuredInvokeVO> sink = new AtomicReference<>(StructuredInvokeVO.builder()
                .runId("RUN1")
                .json(Map.of("a", 1))
                .build());

        AgentRunnerService.completeTrackedRun(store, "RUN1", sink, SignalType.ON_COMPLETE);

        verify(store).complete("RUN1", AgentRunStatus.DONE);
    }

    @Test
    void completeTrackedRun_failedWhenNoResultOrAbnormalEnd() {
        AgentRunEventStore store = mock(AgentRunEventStore.class);
        AtomicReference<StructuredInvokeVO> empty = new AtomicReference<>();

        AgentRunnerService.completeTrackedRun(store, "RUN1", empty, SignalType.ON_COMPLETE);
        AgentRunnerService.completeTrackedRun(store, "RUN1", empty, SignalType.ON_ERROR);
        AgentRunnerService.completeTrackedRun(store, "RUN1", empty, SignalType.CANCEL);

        verify(store, times(3)).complete("RUN1", AgentRunStatus.FAILED);
    }

    @Test
    void openCodeStructuredRun_completesRunSoNextCallIsNotBusy() throws Exception {
        AgentRunnerService service = wire(true);

        StructuredInvokeVO vo = service.runStructured("AG1", content(), "SES1", "op1", null,
                "DEBUG_CONSOLE", null);

        assertThat(vo.getJson()).containsEntry("a", 1);
        ArgumentCaptor<String> runId = ArgumentCaptor.forClass(String.class);
        verify(eventStore).createRun(runId.capture(), eq("SES1"), eq("AG1"));
        // 收尾必须用同一个 runId，否则会话的 running_run 索引清不掉；
        // 这里不加超时等待，直接断言方法返回时已经收尾（doFinally 在 onComplete 之后才跑，靠它会有竞态）
        verify(eventStore, atLeastOnce()).complete(eq(runId.getValue()), eq(AgentRunStatus.DONE));
    }

    @Test
    void openCodeStructuredRun_marksFailedWhenNoStructuredResult() throws Exception {
        AgentRunnerService service = wire(false);

        assertThatThrownBy(() -> service.runStructured("AG1", content(), "SES1", "op1", null,
                "DEBUG_CONSOLE", null))
                .isInstanceOf(BusinessException.class)
                .satisfies(err -> assertThat(((BusinessException) err).getMessage())
                        .as("实际抛出的业务错误")
                        .isEqualTo(StructuredOutputRules.SCHEMA_INVALID));

        verify(eventStore, atLeastOnce()).complete(anyString(), eq(AgentRunStatus.FAILED));
    }

    private AgentRunnerService wire(boolean produceResult) throws Exception {
        AgentDTO agent = new AgentDTO();
        AgentDTO.ConfigSnapshot snapshot = new AgentDTO.ConfigSnapshot();
        snapshot.setEngine("OPENCODE");
        snapshot.setEnableStructuredOutput(true);
        snapshot.setJsonSchema(Map.of("type", "object"));
        agent.setConfigSnapshot(snapshot);

        when(agentQueryService.loadAgentForDebug(eq("AG1"), any())).thenReturn(agent);
        when(engineRunChannelResolver.resolve(any(), any(), any()))
                .thenReturn(EngineRunChannel.NATIVE_HTTP);
        when(sessionCommandService.mergeInvokeContext(eq("SES1"), any(), any())).thenReturn(Map.of());
        when(eventStore.findRunningRunId("SES1")).thenReturn(Optional.empty());
        when(agentMsgFactory.toPersistPayload(any()))
                .thenReturn(new AgentMsgFactory.PersistPayload("hi", InputType.TEXT));
        when(openCodeAgentEngine.run(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    AtomicReference<StructuredInvokeVO> sink = invocation.getArgument(7);
                    return Flux.defer(() -> {
                        if (produceResult) {
                            sink.set(StructuredInvokeVO.builder()
                                    .sessionNum("SES1")
                                    .runId("RUN1")
                                    .json(Map.of("a", 1))
                                    .build());
                        }
                        return Flux.<AgentInvokeFrame>empty();
                    });
                });

        AgentRunnerService service = new AgentRunnerService();
        setField(service, "agentQueryService", agentQueryService);
        setField(service, "sessionCommandService", sessionCommandService);
        setField(service, "agentMsgFactory", agentMsgFactory);
        setField(service, "eventStore", eventStore);
        setField(service, "openCodeAgentEngine", openCodeAgentEngine);
        setField(service, "engineRunChannelResolver", engineRunChannelResolver);
        return service;
    }

    private static NormalizedInvokeContent content() {
        return NormalizedInvokeContent.builder()
                .text("hi")
                .attachments(List.of())
                .build();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
