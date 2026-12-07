package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * ACP 预热只会起桥，不得写 MCP 文件。
 * <p>
 * 回归背景：预热固定写 {@code .agentops-mcp.json = []}，而 ACP 只在 session/new 接收
 * mcpServers。预热先建好空会话后，首问落盘的 FunctionCall 本地 MCP 永远不会注册，
 * 表现为 OpenCode 引擎看不到任何 FunctionCall 工具。
 */
class AcpWarmupServiceTest {

    private static final String MCP_FILE = ".agentops-mcp.json";

    private AcpRunProperties properties;
    private AcpBridgeClient bridgeClient;
    private AcpScriptRepository scriptRepository;
    private SessionSandboxProvisioner sandboxProvisioner;
    private SandboxProperties sandboxProperties;
    private AcpWarmupService service;

    @BeforeEach
    void setUp() {
        properties = new AcpRunProperties();
        properties.setEnabled(true);
        AcpRunProperties.Profile profile = new AcpRunProperties.Profile();
        profile.setCommand("opencode");
        profile.setArgs(List.of("acp"));
        properties.setProfiles(Map.of("opencode", profile));

        bridgeClient = mock(AcpBridgeClient.class);
        scriptRepository = mock(AcpScriptRepository.class);
        when(scriptRepository.bridgeScript()).thenReturn("bridge");
        when(scriptRepository.turnScript()).thenReturn("turn");
        sandboxProvisioner = mock(SessionSandboxProvisioner.class);
        when(sandboxProvisioner.ensure(anyString(), anyString(), any(), anyMap(), any(), any()))
                .thenReturn("inst-1");
        sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.resolveWorkspaceRoot()).thenReturn("/workspace");

        AgentEngineProperties engineProperties = new AgentEngineProperties();
        engineProperties.setBridgeBaseUrl("https://be.example.com");
        engineProperties.setBridgeToken("tok");
        engineProperties.setToolTimeout(Duration.ofMinutes(30));

        service = new AcpWarmupService(properties, bridgeClient, scriptRepository,
                sandboxProvisioner, engineProperties, sandboxProperties);
    }

    @Test
    @DisplayName("预热不写 MCP 文件，避免覆盖首问的 FunctionCall MCP 配置")
    void warmup_doesNotWriteMcpFile() {
        AgentDTO agent = AgentDTO.builder()
                .num("AG1")
                .configSnapshot(AgentDTO.ConfigSnapshot.builder()
                        .engine("ACP")
                        .engineProfile("OPENCODE")
                        .name("agent")
                        .modelId("model-1")
                        .build())
                .build();

        service.warmup(agent, "SES1", "user-1", "WS1");

        ArgumentCaptor<Map<String, String>> filesCaptor = ArgumentCaptor.forClass(Map.class);
        verify(bridgeClient).pushWorkspace(eq("inst-1"), eq("SES1"), anyMap(), eq("/workspace"),
                filesCaptor.capture());
        assertThat(filesCaptor.getValue()).doesNotContainKey(MCP_FILE);
    }
}
