package ink.garry.rd.agent.ws.application.agentrunner.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 用户主动取消：鉴权 + 置跨实例标志 + 释放本地句柄与挂起表单。
 */
class AgentRunCancelServiceTest {

    private AgentRunEventStore eventStore;
    private AgentRunCancelRegistry registry;
    private UserInputHitlService hitlService;
    private AgentQueryService agentQueryService;
    private AgentRunCancelService service;

    @BeforeEach
    void setUp() {
        eventStore = mock(AgentRunEventStore.class);
        registry = new AgentRunCancelRegistry();
        hitlService = mock(UserInputHitlService.class);
        agentQueryService = mock(AgentQueryService.class);
        service = new AgentRunCancelService(eventStore, registry, hitlService, agentQueryService);
    }

    @Test
    void cancelForAgent_flagsStoreReleasesHitlAndLocalHandle() {
        when(eventStore.getMeta("RUN1")).thenReturn(Optional.of(running("AGT-1")));
        AtomicInteger local = new AtomicInteger();
        registry.register("RUN1", local::incrementAndGet);

        service.cancelForAgent("RUN1", "AGT-1");

        verify(eventStore).requestCancel("RUN1");
        verify(hitlService).cancelByRunId("RUN1");
        assertThat(local).hasValue(1);
    }

    @Test
    void cancelForAgent_rejectsOtherAgent() {
        when(eventStore.getMeta("RUN1")).thenReturn(Optional.of(running("AGT-1")));

        assertThatThrownBy(() -> service.cancelForAgent("RUN1", "AGT-2"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(BizCode.API_KEY_AGENT_MISMATCH.getCode()));
        verify(eventStore, never()).requestCancel("RUN1");
    }

    @Test
    void cancelForWorkspace_rejectsForeignWorkspace() {
        when(eventStore.getMeta("RUN1")).thenReturn(Optional.of(running("AGT-1")));
        AgentDTO agent = new AgentDTO();
        agent.setWorkspaceNum("WS-OTHER");
        when(agentQueryService.findAgentByNum("AGT-1")).thenReturn(agent);

        assertThatThrownBy(() -> service.cancelForWorkspace("RUN1", "WS-MINE"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(BizCode.FORBIDDEN.getCode()));
        verify(eventStore, never()).requestCancel("RUN1");
    }

    @Test
    void cancelForWorkspace_allowsOwnWorkspace() {
        when(eventStore.getMeta("RUN1")).thenReturn(Optional.of(running("AGT-1")));
        AgentDTO agent = new AgentDTO();
        agent.setWorkspaceNum("WS-MINE");
        when(agentQueryService.findAgentByNum("AGT-1")).thenReturn(agent);

        service.cancelForWorkspace("RUN1", "WS-MINE");

        verify(eventStore).requestCancel("RUN1");
    }

    @Test
    void missingRun_throwsRunNotFound() {
        when(eventStore.getMeta("RUNgone")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.cancelForAgent("RUNgone", "AGT-1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(BizCode.RUN_NOT_FOUND.getCode()));
    }

    @Test
    void terminalRun_throwsRunNotRunning() {
        when(eventStore.getMeta("RUNdone")).thenReturn(Optional.of(new AgentRunEventStore.AgentRunMeta(
                "RUNdone", "SES1", "AGT-1", AgentRunStatus.DONE, 9)));

        assertThatThrownBy(() -> service.cancelForAgent("RUNdone", "AGT-1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(BizCode.RUN_NOT_RUNNING.getCode()));
        verify(eventStore, never()).requestCancel("RUNdone");
    }

    @Test
    void blankRunId_throwsInvalidParam() {
        assertThatThrownBy(() -> service.cancelForAgent(" ", "AGT-1"))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getCode())
                        .isEqualTo(BizCode.INVALID_PARAM.getCode()));
    }

    private static AgentRunEventStore.AgentRunMeta running(String agentNum) {
        return new AgentRunEventStore.AgentRunMeta(
                "RUN1", "SES1", agentNum, AgentRunStatus.RUNNING, 1);
    }
}
