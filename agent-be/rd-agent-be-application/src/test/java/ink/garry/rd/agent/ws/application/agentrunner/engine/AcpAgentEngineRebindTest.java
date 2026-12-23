package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxKeepAliveService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.attachment.gateway.OssObjectGateway;
import ink.garry.rd.agent.ws.domain.session.gateway.SessionReadGateway;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.Disposable;

/**
 * ACP 引擎沙箱失效换绑与重试契约。
 */
class AcpAgentEngineRebindTest {

    private static final String SESSION = "SES-RETRY";
    private static final String KEY_PREFIX = "acp:sandbox:";
    private static final String SANDBOX_KEY = KEY_PREFIX + SESSION;

    private SessionSandboxProvisioner sandboxProvisioner;
    private SessionSandboxKeepAliveService sandboxKeepAlive;
    private OpenCodeToolBridgeService toolBridgeService;
    private ModelCredentialResolver modelCredentialResolver;
    private AcpBridgeClient bridgeClient;
    private AcpScriptRepository scriptRepository;
    private AgentDTO agent;
    private AgentDTO.ConfigSnapshot snapshot;
    private AcpAgentEngine engine;

    @BeforeEach
    void setUp() {
        sandboxProvisioner = mock(SessionSandboxProvisioner.class);
        sandboxKeepAlive = mock(SessionSandboxKeepAliveService.class);
        toolBridgeService = mock(OpenCodeToolBridgeService.class);
        modelCredentialResolver = mock(ModelCredentialResolver.class);
        bridgeClient = mock(AcpBridgeClient.class);
        scriptRepository = mock(AcpScriptRepository.class);

        snapshot = AgentDTO.ConfigSnapshot.builder()
                .name("demo")
                .engine("ACP")
                .engineProfile("OPENCODE")
                .modelId("model-1")
                .build();
        agent = AgentDTO.builder().num("AGT1").name("demo").configSnapshot(snapshot).build();

        EngineConfigRenderer renderer = mock(EngineConfigRenderer.class);
        when(renderer.profile()).thenReturn(AcpEngineProfile.OPENCODE);
        when(renderer.render(any(EngineConfigContext.class))).thenReturn(Map.of("opencode.json", "{}"));
        when(renderer.env(any(EngineConfigContext.class))).thenReturn(Map.of());

        when(modelCredentialResolver.resolve("model-1"))
                .thenReturn(new ModelCredential("model-1", "https://api.example.com", "key"));
        when(sandboxProvisioner.mergeWithSandboxEnv(eq(snapshot), anyMap()))
                .thenAnswer(invocation -> new LinkedHashMap<>());
        when(scriptRepository.bridgeScript()).thenReturn("# bridge");
        when(scriptRepository.turnScript()).thenReturn("# turn");
        when(scriptRepository.execWrapperScript()).thenReturn("# exec");
        when(toolBridgeService.fcToolsJson(eq(snapshot), anyMap())).thenReturn("");
        when(sandboxKeepAlive.start(anyString(), anyString())).thenReturn(mock(Disposable.class));

        engine = new AcpAgentEngine(
                sandboxProvisioner, sandboxKeepAlive, toolBridgeService, modelCredentialResolver,
                List.of(renderer), bridgeClient, scriptRepository, new AcpRunProperties(),
                new AgentEngineProperties(), new SandboxProperties(), mock(ToolQueryService.class),
                mock(ToolRunnerFactory.class), mock(UserInputHitlService.class),
                mock(SessionReadGateway.class), mock(OssObjectGateway.class));
    }

    @Test
    @DisplayName("无可见输出前沙箱失效：清理旧实例，换绑新沙箱重试成功")
    @SuppressWarnings("unchecked")
    void run_deadBeforeVisibleOutput_rebindsAndRetriesOnce() {
        when(sandboxProvisioner.ensure(eq(KEY_PREFIX), eq(SESSION), eq(snapshot),
                anyMap(), any(), isNull())).thenReturn("inst-old");
        when(sandboxProvisioner.isAlive("inst-old")).thenReturn(false);
        when(sandboxProvisioner.rebind(eq(KEY_PREFIX), eq(SESSION), eq(snapshot),
                anyMap(), any(), eq("inst-old"), isNull())).thenReturn("inst-new");
        doThrow(new RuntimeException("HTTP 410 gone"))
                .when(bridgeClient).ensureBridge(eq("inst-old"), eq(SESSION), anyMap(), anyString());

        List<AgentInvokeFrame> frames = invokeRun();

        assertThat(frames).isNotNull();
        verify(sandboxProvisioner).rebind(eq(KEY_PREFIX), eq(SESSION), eq(snapshot),
                anyMap(), any(), eq("inst-old"), isNull());
        verify(bridgeClient).pushWorkspace(eq("inst-new"), eq(SESSION), anyMap(),
                anyString(), anyMap());
        verify(bridgeClient).ensureBridge(eq("inst-new"), eq(SESSION), anyMap(), anyString());
        verify(bridgeClient).runTurn(eq("inst-new"), eq(SESSION), anyMap(), anyString(),
                any(Consumer.class));
        verify(sandboxKeepAlive, times(2)).start(eq(SANDBOX_KEY), anyString());
        verify(bridgeClient, never()).cleanupTurnEnvFiles(
                anyString(), anyString(), anyMap(), anyString());
    }

    @Test
    @DisplayName("已产生可见输出后失败：不换绑重试，直接向上报错")
    @SuppressWarnings("unchecked")
    void run_failureAfterVisibleOutput_doesNotRetry() {
        when(sandboxProvisioner.ensure(eq(KEY_PREFIX), eq(SESSION), eq(snapshot),
                anyMap(), any(), isNull())).thenReturn("inst-old");
        when(sandboxProvisioner.isAlive("inst-old")).thenReturn(false);
        doAnswer(invocation -> {
            Consumer<String> onLine = invocation.getArgument(4);
            onLine.accept("FRAME\tM\t{\"text\":\"hi\"}");
            throw new RuntimeException("HTTP 410 gone");
        }).when(bridgeClient).runTurn(eq("inst-old"), eq(SESSION), anyMap(), anyString(),
                any(Consumer.class));

        assertThatThrownBy(this::invokeRun)
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("HTTP 410");

        verify(sandboxProvisioner, never()).rebind(
                anyString(), anyString(), any(), anyMap(), any(), anyString(), any());
        verify(sandboxProvisioner, never()).isAlive(anyString());
        verify(bridgeClient, times(1)).runTurn(anyString(), anyString(), anyMap(), anyString(),
                any(Consumer.class));
    }

    private List<AgentInvokeFrame> invokeRun() {
        NormalizedInvokeContent content = NormalizedInvokeContent.builder().text("hello").build();
        return engine.run(agent, content, SESSION, "op", "WS", "RUN1", null, null, Map.of())
                .collectList()
                .block(Duration.ofSeconds(5));
    }
}
