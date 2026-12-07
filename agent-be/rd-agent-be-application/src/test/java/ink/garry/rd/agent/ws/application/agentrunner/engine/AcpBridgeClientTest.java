package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AcpBridgeClientTest {

    private OpenSandboxExecBridge execBridge;
    private AcpBridgeClient client;

    @BeforeEach
    void setUp() {
        execBridge = mock(OpenSandboxExecBridge.class);
        SandboxProperties sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.getTtlMinutes()).thenReturn(60L);
        client = new AcpBridgeClient(execBridge, sandboxProperties, new AcpRunProperties());
    }

    @Test
    @DisplayName("拉起桥时校验脚本指纹，过期的运行进程被淘汰，热修对存量沙箱生效")
    void startBridge_evictsStaleProcess() throws Exception {
        when(execBridge.exec(anyString(), anyString(), anyMap(), anyLong(), anyString()))
                .thenReturn(new OpenSandboxCommandResult(0, "", ""));

        client.ensureBridge("inst-1", "SES1", Map.of(), "/workspace");

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(execBridge, atLeastOnce()).exec(eq("inst-1"), eq("SES1"), anyMap(), anyLong(),
                captor.capture());
        String command = captor.getAllValues().get(0);
        assertThat(command)
                .contains("flock -n .agentops-acp.lock")
                .contains("cat .agentops-acp.running.sha")
                .contains("sha256sum .agentops-acp-bridge.py")
                .contains("expected=${expected%% *}")
                .contains("grep -qaF .agentops-acp-bridge.py /proc/")
                .contains("kill $(cat .agentops-acp.pid)")
                .contains("rm -f .agentops-acp.port .agentops-acp.running.sha");
    }
}
