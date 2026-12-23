package ink.garry.rd.agent.ws.application.agentrunner.harness.opensandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.lifecycle.SessionSandboxLifecycleService;
import ink.garry.rd.agent.ws.application.sandbox.lifecycle.SessionSandboxSkillProjector;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.sandbox.acs.AcsE2bSandboxClient;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AcsAgentSandboxExecBridgeTest {

    private AcsE2bSandboxClient client;
    private SandboxPoolService poolService;
    private SessionSandboxLifecycleService lifecycle;
    private SessionSandboxSkillProjector projector;
    private AcsAgentSandboxExecBridge bridge;

    @BeforeEach
    void setUp() {
        client = mock(AcsE2bSandboxClient.class);
        poolService = mock(SandboxPoolService.class);
        lifecycle = mock(SessionSandboxLifecycleService.class);
        projector = mock(SessionSandboxSkillProjector.class);
        bridge = new AcsAgentSandboxExecBridge(client, poolService, lifecycle, projector);
    }

    @Test
    @DisplayName("解析/重建失败时向上抛错，不再返回已失效的旧实例编号")
    void resolveInstanceId_failure_propagatesInsteadOfReturningStale() {
        when(lifecycle.ensureAliveOrRebindForUse(
                "SES1", "stale", "SBX1", "AGT1", "agent-exec"))
                .thenThrow(new IllegalStateException("rebind failed"));

        assertThatThrownBy(() -> bridge.resolveInstanceId("stale", "SES1", "SBX1", "AGT1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("沙箱实例不可用或重建失败")
                .hasMessageContaining("rebind failed");
    }

    @Test
    @DisplayName("exec 命中已销毁容器时换绑一次并在新实例重试成功")
    void exec_deadContainer_rebindsAndRetriesOnce() throws Exception {
        doThrow(new RuntimeException("HTTP 404 sandbox not found"))
                .when(client).exec(anyString(), anyString());
        when(lifecycle.ensureAliveOrRebindForUse(
                "SES1", "stale", null, null, "agent-exec-rebind"))
                .thenReturn("live");
        doReturn(new AcsE2bSandboxClient.ExecResult(0, "hi\n", ""))
                .when(client).exec("live", "echo hi");

        OpenSandboxCommandResult result = bridge.exec(
                "stale", "SES1", Map.of(), 10, "echo hi");

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("hi\n");
        verify(client).exec("live", "echo hi");
        verify(poolService).markSessionActive("SES1");
    }

    @Test
    @DisplayName("exec 遇到非容器死亡错误时不换绑，直接抛出")
    void exec_nonDeadError_doesNotRebind() throws Exception {
        doThrow(new RuntimeException("HTTP 401 unauthorized"))
                .when(client).exec(anyString(), anyString());

        assertThatThrownBy(() -> bridge.exec("stale", "SES1", Map.of(), 10, "echo hi"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("401");

        verify(lifecycle, never()).ensureAliveOrRebindForUse(
                anyString(), anyString(), any(), any(), anyString());
    }
}
