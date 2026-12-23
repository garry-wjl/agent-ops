package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

/**
 * ACP 预热契约：技能必须在起引擎前落盘，且不得写 MCP / prompt。
 * <p>
 * 回归背景：
 * <ul>
 *   <li>OpenCode 在<b>进程启动</b>时扫描技能目录并永久缓存，仅重建会话不会重扫；</li>
 *   <li>预热原先只写桥脚本与引擎描述，首问才落盘技能，导致整个会话看不到 Skill 及附件；</li>
 *   <li>预热固定写 {@code .agentops-mcp.json = []}，会让 FunctionCall 本地 MCP 永远不注册。</li>
 * </ul>
 */
class AcpWarmupServiceTest {

    private static final String MCP_FILE = ".agentops-mcp.json";
    private static final String SKILL_DIR = ".opencode/skill/";

    private AcpRunProperties properties;
    private AcpBridgeClient bridgeClient;
    private AcpScriptRepository scriptRepository;
    private SessionSandboxProvisioner sandboxProvisioner;
    private SandboxProperties sandboxProperties;
    private StubSkillRenderer renderer;
    private ModelCredentialResolver modelCredentialResolver;
    private AcpWarmupService service;

    /** 只暴露技能文件的最简渲染器：预热只需技能目录，无需真实 OpenCode 配置。 */
    private static final class StubSkillRenderer implements EngineConfigRenderer {

        private final Map<String, String> rendered = new LinkedHashMap<>();

        @Override
        public AcpEngineProfile profile() {
            return AcpEngineProfile.OPENCODE;
        }

        @Override
        public List<String> skillPrefixes() {
            return List.of(SKILL_DIR);
        }

        @Override
        public Map<String, String> render(EngineConfigContext context) {
            return rendered;
        }
    }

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
        when(scriptRepository.execWrapperScript()).thenReturn("#!/bin/bash\nexec \"$@\"\n");
        sandboxProvisioner = mock(SessionSandboxProvisioner.class);
        when(sandboxProvisioner.ensure(anyString(), anyString(), any(), anyMap(), any(), any()))
                .thenReturn("inst-1");
        sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.resolveWorkspaceRoot()).thenReturn("/workspace");

        AgentEngineProperties engineProperties = new AgentEngineProperties();
        engineProperties.setBridgeBaseUrl("https://be.example.com");
        engineProperties.setBridgeToken("tok");
        engineProperties.setToolTimeout(Duration.ofMinutes(30));

        renderer = new StubSkillRenderer();
        renderer.rendered.put(SKILL_DIR + "SK1/SKILL.md", "# root");
        renderer.rendered.put(SKILL_DIR + "SK1/references/guide.md", "# guide");
        renderer.rendered.put(".agentops-prompt.txt", "should-not-be-pushed");

        modelCredentialResolver = mock(ModelCredentialResolver.class);
        when(modelCredentialResolver.resolve(anyString()))
                .thenReturn(new ModelCredential("gpt-test", "https://api.example.com", "k"));

        service = new AcpWarmupService(properties, bridgeClient, scriptRepository,
                sandboxProvisioner, mock(ink.garry.rd.agent.ws.application.sandbox.SessionSandboxKeepAliveService.class),
                engineProperties, sandboxProperties,
                List.of(renderer), modelCredentialResolver);
    }

    private AgentDTO agent() {
        return AgentDTO.builder()
                .num("AG1")
                .configSnapshot(AgentDTO.ConfigSnapshot.builder()
                        .engine("ACP")
                        .engineProfile("OPENCODE")
                        .name("agent")
                        .modelId("model-1")
                        .build())
                .build();
    }

    @Test
    @DisplayName("预热在起引擎前落盘技能树与指纹，保证引擎启动即能扫到 Skill 附件")
    void warmup_writesSkillsBeforeStartingBridge() {
        service.warmup(agent(), "SES1", "user-1", "WS1");

        ArgumentCaptor<Map<String, String>> filesCaptor = ArgumentCaptor.forClass(Map.class);
        verify(bridgeClient).pushWorkspace(eq("inst-1"), eq("SES1"), anyMap(), eq("/workspace/opencode/SES1/workspace"),
                filesCaptor.capture());
        Map<String, String> files = filesCaptor.getValue();

        assertThat(files).containsEntry(SKILL_DIR + "SK1/SKILL.md", "# root");
        assertThat(files).containsEntry(SKILL_DIR + "SK1/references/guide.md", "# guide");
        assertThat(files).containsKey(".agentops-skills.sha");
        assertThat(files.get(".agentops-skills.sha")).isEqualTo(
                AcpAgentEngine.skillStamp(files, renderer.skillPrefixes()));
        assertThat(files.get(".agentops-skills.sha")).isNotBlank();
        // 每轮文件与 MCP 不得由预热写入
        assertThat(files).doesNotContainKey(".agentops-prompt.txt");
        assertThat(files).doesNotContainKey(MCP_FILE);

        InOrder order = inOrder(bridgeClient);
        order.verify(bridgeClient).pushWorkspace(eq("inst-1"), eq("SES1"), anyMap(),
                eq("/workspace/opencode/SES1/workspace"), anyMap());
        order.verify(bridgeClient).ensureBridge(eq("inst-1"), eq("SES1"), anyMap(), eq("/workspace/opencode/SES1/workspace"));
    }

    @Test
    @DisplayName("预热不写 MCP 文件，避免覆盖首问的 FunctionCall MCP 配置")
    void warmup_doesNotWriteMcpFile() {
        service.warmup(agent(), "SES1", "user-1", "WS1");

        ArgumentCaptor<Map<String, String>> filesCaptor = ArgumentCaptor.forClass(Map.class);
        verify(bridgeClient).pushWorkspace(eq("inst-1"), eq("SES1"), anyMap(), eq("/workspace/opencode/SES1/workspace"),
                filesCaptor.capture());
        assertThat(filesCaptor.getValue()).doesNotContainKey(MCP_FILE);
    }
}
