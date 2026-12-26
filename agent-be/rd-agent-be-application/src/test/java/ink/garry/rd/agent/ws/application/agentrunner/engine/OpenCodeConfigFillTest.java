package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.application.skill.SkillQueryService;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.client.agent.OpenCodeContextSetting;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.tool.dto.ToolDTO;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.domain.tool.valueobject.CreationMode;
import ink.garry.rd.agent.ws.domain.tool.valueobject.ToolType;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.skill.agentscope.AgentScopeSkillRepositoryAdapter;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.tool.AgentTool;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OpenCode 配置补齐：skillRefs / temperature / 远程 MCP / FC local MCP / headerEnv。
 */
class OpenCodeConfigFillTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OpenCodeAgentEngine engine;
    private OpenCodeToolBridgeService toolBridgeService;
    private AgentScopeSkillRepositoryAdapter skillRepo;
    private SkillQueryService skillQueryService;
    private ToolQueryService toolQueryService;
    private ToolRunnerFactory toolRunnerFactory;
    private AgentEngineProperties agentEngineProperties;

    @BeforeEach
    void setUp() throws Exception {
        engine = new OpenCodeAgentEngine();
        toolBridgeService = mock(OpenCodeToolBridgeService.class);
        skillRepo = mock(AgentScopeSkillRepositoryAdapter.class);
        skillQueryService = mock(SkillQueryService.class);
        toolQueryService = mock(ToolQueryService.class);
        toolRunnerFactory = mock(ToolRunnerFactory.class);
        agentEngineProperties = new AgentEngineProperties();
        agentEngineProperties.setBridgeToken("tok");
        agentEngineProperties.setBridgeBaseUrl("https://be.example.com");
        SandboxProperties sandboxProperties = new SandboxProperties();
        sandboxProperties.setOpencodeServerPassword("test-pass");

        setField(engine, "objectMapper", objectMapper);
        setField(engine, "toolBridgeService", toolBridgeService);
        setField(engine, "agentScopeSkillRepositoryAdapter", skillRepo);
        setField(engine, "skillQueryService", skillQueryService);
        setField(engine, "toolQueryService", toolQueryService);
        setField(engine, "toolRunnerFactory", toolRunnerFactory);
        setField(engine, "agentEngineProperties", agentEngineProperties);
        setField(engine, "sandboxProperties", sandboxProperties);
        AcpScriptRepository acpScriptRepository = mock(AcpScriptRepository.class);
        when(acpScriptRepository.execWrapperScript()).thenReturn("#!/bin/bash\nexec \"$@\"\n");
        setField(engine, "acpScriptRepository", acpScriptRepository);

        SessionSandboxProvisioner sessionSandboxProvisioner = mock(SessionSandboxProvisioner.class);
        when(sessionSandboxProvisioner.mergeWithSandboxEnv(any(), anyMap()))
                .thenAnswer(invocation -> {
                    Map<String, String> overlay = invocation.getArgument(1);
                    return new HashMap<>(overlay);
                });
        setField(engine, "sessionSandboxProvisioner", sessionSandboxProvisioner);

        when(toolBridgeService.loadInboundHeaders(any())).thenReturn(Map.of());
        when(toolBridgeService.buildBoundFunctionTools(any(), anyMap())).thenReturn(List.of());
    }

    @Test
    void buildSkillFiles_prefersSkillRefsPinnedVersion() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .skillNums(List.of("SK-OLD"))
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK1")
                        .versionNum("VER-9")
                        .build()))
                .build();
        when(skillRepo.getSkillByVersion("SK1", "VER-9")).thenReturn(AgentSkill.builder()
                .name("SK1")
                .description("d")
                .skillContent("# pinned")
                .build());

        @SuppressWarnings("unchecked")
        Map<String, String> files = (Map<String, String>) invokePrivate(
                engine, "buildSkillFiles",
                new Class<?>[]{AgentDTO.ConfigSnapshot.class, String.class},
                snap, "WS1");

        assertEquals("# pinned", files.get(".opencode/skill/SK1/SKILL.md"));
        verify(skillRepo).getSkillByVersion("SK1", "VER-9");
        verify(skillRepo, never()).getSkill(any());
    }

    @Test
    void buildSkillFiles_fallsBackToSkillNums() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .skillNums(List.of("SK2"))
                .build();
        when(skillRepo.getSkill("SK2")).thenReturn(AgentSkill.builder()
                .name("SK2")
                .description("d")
                .skillContent("# current")
                .build());

        @SuppressWarnings("unchecked")
        Map<String, String> files = (Map<String, String>) invokePrivate(
                engine, "buildSkillFiles",
                new Class<?>[]{AgentDTO.ConfigSnapshot.class, String.class},
                snap, "WS1");

        assertEquals("# current", files.get(".opencode/skill/SK2/SKILL.md"));
        verify(skillRepo).getSkill("SK2");
    }

    @Test
    void buildSkillFiles_injectsResourceTree() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .skillNums(List.of("SK3"))
                .build();
        Map<String, String> resources = new LinkedHashMap<>();
        resources.put("references/guide.md", "# guide");
        resources.put("assets/logo.png", "base64:iVBORw0KGgo=");
        resources.put("../evil.md", "x");
        when(skillRepo.getSkill("SK3")).thenReturn(AgentSkill.builder()
                .name("SK3")
                .description("d")
                .skillContent("# root")
                .resources(resources)
                .build());

        @SuppressWarnings("unchecked")
        Map<String, String> files = (Map<String, String>) invokePrivate(
                engine, "buildSkillFiles",
                new Class<?>[]{AgentDTO.ConfigSnapshot.class, String.class},
                snap, "WS1");

        assertEquals("# root", files.get(".opencode/skill/SK3/SKILL.md"));
        assertEquals("# guide", files.get(".opencode/skill/SK3/references/guide.md"));
        assertEquals(AcpWorkspaceLayout.BINARY_CONTENT_PREFIX + "iVBORw0KGgo=",
                files.get(".opencode/skill/SK3/assets/logo.png"));
        assertFalse(files.containsKey(".opencode/skill/SK3/../evil.md"));
    }

    @Test
    void buildSkillFiles_blankContentFails() {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK-EMPTY")
                        .versionNum("V1")
                        .build()))
                .build();
        when(skillRepo.getSkillByVersion("SK-EMPTY", "V1")).thenReturn(AgentSkill.builder()
                .name("SK-EMPTY")
                .description("d")
                .skillContent("  ")
                .build());

        assertThrows(BusinessException.class, () -> invokePrivate(
                engine, "buildSkillFiles",
                new Class<?>[]{AgentDTO.ConfigSnapshot.class, String.class},
                snap, "WS1"));
    }

    @Test
    void openCodeConfig_writesTemperatureAndRemoteMcpAndLocalFc() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .temperature(0.35)
                .toolNums(List.of("TOOL-MCP"))
                .build();
        ToolDTO mcp = ToolDTO.builder()
                .num("TOOL-MCP")
                .type(ToolType.MCP.name())
                .creationMode(CreationMode.REMOTE.name())
                .build();
        when(toolQueryService.findByNum("TOOL-MCP")).thenReturn(mcp);
        when(toolRunnerFactory.resolveRemoteMcpEndpoint(eq(mcp), anyMap()))
                .thenReturn(new ToolRunnerFactory.RemoteMcpEndpoint(
                        "https://mcp.example.com/sse",
                        Map.of("Authorization", "Bearer x")));

        ModelCredential cred = new ModelCredential("gpt-test", "https://api.example.com", "k");
        String json = engine.openCodeConfig(snap, cred, Map.of("X-A", "1"), true);
        JsonNode root = objectMapper.readTree(json);

        assertEquals(0.35, root.path("providers").path("agentops").path("models")
                .path("gpt-test").path("temperature").asDouble(), 1e-9);
        JsonNode servers = root.path("mcp").path("servers");
        assertFalse(root.path("mcp").has("TOOL-MCP"));
        assertFalse(root.path("mcp").has(OpenCodeAgentEngine.FC_MCP_NAME));
        JsonNode remote = servers.path("TOOL-MCP");
        assertEquals("remote", remote.path("type").asText());
        assertFalse(remote.path("codemode").asBoolean());
        assertEquals("https://mcp.example.com/sse", remote.path("url").asText());
        assertEquals("Bearer x", remote.path("headers").path("Authorization").asText());
        JsonNode local = servers.path(OpenCodeAgentEngine.FC_MCP_NAME);
        assertEquals("local", local.path("type").asText());
        assertFalse(local.path("codemode").asBoolean());
        assertEquals("python3", local.path("command").get(0).asText());
        assertEquals(OpenCodeAgentEngine.FC_MCP_SCRIPT, local.path("command").get(1).asText());
        assertFalse(local.has("args"));
    }

    @Test
    void openCodeConfig_omitsTemperatureWhenNull() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder().build();
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        String json = engine.openCodeConfig(snap, cred, Map.of(), false);
        JsonNode model = objectMapper.readTree(json).path("providers").path("agentops")
                .path("models").path("m1");
        assertFalse(model.has("temperature"));
        assertFalse(model.has("limit"));
        JsonNode mcp = objectMapper.readTree(json).path("mcp");
        assertTrue(mcp.isObject());
        assertTrue(mcp.isEmpty());
        assertFalse(objectMapper.readTree(json).has("compaction"));
    }

    @Test
    void openCodeConfig_writesContextLimitAndCompactionTrigger() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .openCodeContext(openCodeContext(200_000, 128_000, 16_000, 100_000))
                .build();
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        JsonNode root = objectMapper.readTree(engine.openCodeConfig(snap, cred, Map.of(), false));
        JsonNode limit = root.path("providers").path("agentops").path("models").path("m1").path("limit");

        assertEquals(200_000, limit.path("context").asInt());
        assertEquals(128_000, limit.path("input").asInt());
        assertEquals(16_000, limit.path("output").asInt());
        assertTrue(root.path("compaction").path("auto").asBoolean());
        assertEquals(28_000, root.path("compaction").path("buffer").asInt());
    }

    @Test
    void openCodeConfig_partialContextConfigOnlyWritesProvidedFields() throws Exception {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .openCodeContext(openCodeContext(300_000, null, null, 240_000))
                .build();
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        JsonNode root = objectMapper.readTree(engine.openCodeConfig(snap, cred, Map.of(), false));
        JsonNode limit = root.path("providers").path("agentops").path("models").path("m1").path("limit");

        assertEquals(300_000, limit.path("context").asInt());
        assertFalse(limit.has("input"));
        assertFalse(limit.has("output"));
        assertEquals(60_000, root.path("compaction").path("buffer").asInt());
    }

    @Test
    void openCodeConfig_invalidCompactionTriggerFails() {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .openCodeContext(openCodeContext(100_000, null, null, 100_000))
                .build();
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        assertThrows(BusinessException.class, () -> engine.openCodeConfig(snap, cred, Map.of(), false));
    }

    @Test
    void workspaceFingerprint_includesSkillRefsAndTemperature() {
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        AgentDTO.ConfigSnapshot a = AgentDTO.ConfigSnapshot.builder()
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK1").versionNum("V1").build()))
                .temperature(0.2)
                .build();
        AgentDTO.ConfigSnapshot b = AgentDTO.ConfigSnapshot.builder()
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK1").versionNum("V2").build()))
                .temperature(0.2)
                .build();
        AgentDTO.ConfigSnapshot c = AgentDTO.ConfigSnapshot.builder()
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK1").versionNum("V1").build()))
                .temperature(0.9)
                .build();
        AgentDTO.ConfigSnapshot d = AgentDTO.ConfigSnapshot.builder()
                .skillRefs(List.of(AgentDTO.ConfigSnapshot.SkillRef.builder()
                        .skillNum("SK1").versionNum("V1").build()))
                .temperature(0.2)
                .openCodeContext(openCodeContext(400_000, null, null, null))
                .build();
        assertNotEquals(OpenCodeAgentEngine.workspaceFingerprint(a, cred),
                OpenCodeAgentEngine.workspaceFingerprint(b, cred));
        assertNotEquals(OpenCodeAgentEngine.workspaceFingerprint(a, cred),
                OpenCodeAgentEngine.workspaceFingerprint(c, cred));
        assertNotEquals(OpenCodeAgentEngine.workspaceFingerprint(a, cred),
                OpenCodeAgentEngine.workspaceFingerprint(d, cred));
    }

    @Test
    void mergeRuntimeEnv_injectsHeaderEnvAndBridge() throws Exception {
        when(toolBridgeService.loadInboundHeaders("SES-1"))
                .thenReturn(Map.of("X-Tenant-Token", "secret"));
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .headerEnvInjectEnabled(true)
                .headerEnvMappings(List.of(AgentDTO.ConfigSnapshot.HeaderEnvMapping.builder()
                        .headerName("X-Tenant-Token")
                        .envName("TENANT_TOKEN")
                        .build()))
                .build();
        Map<String, String> env = new HashMap<>();
        invokePrivate(engine, "mergeRuntimeEnv",
                new Class<?>[]{String.class, AgentDTO.ConfigSnapshot.class, Map.class},
                "SES-1", snap, env);

        assertEquals("secret", env.get("TENANT_TOKEN"));
        assertEquals("SES-1", env.get("AGENTOPS_SESSION_NUM"));
        assertEquals("https://be.example.com", env.get("AGENTOPS_BRIDGE_BASE_URL"));
        assertEquals("tok", env.get("AGENTOPS_BRIDGE_TOKEN"));
    }

    @Test
    void buildStaticWorkspaceFiles_writesFcArtifactsWhenBound() throws Exception {
        AgentTool fc = mock(AgentTool.class);
        when(fc.getName()).thenReturn("ping_api");
        when(fc.getDescription()).thenReturn("ping");
        when(fc.getParameters()).thenReturn(Map.of("type", "object"));
        when(toolBridgeService.buildBoundFunctionTools(any(), anyMap())).thenReturn(List.of(fc));

        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder().build();
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "key");
        Map<String, String> files = engine.buildStaticWorkspaceFiles("WS1", snap, cred, "SES-9");

        assertTrue(files.containsKey(OpenCodeAgentEngine.FC_MCP_SCRIPT));
        assertTrue(files.containsKey(AcpWorkspaceLayout.EXEC_WRAPPER));
        assertTrue(files.get(AcpWorkspaceLayout.EXEC_WRAPPER).contains("exec \"$@\""));
        // 工具清单已改为每轮文件，不再进静态 bundle
        assertFalse(files.containsKey(OpenCodeAgentEngine.FC_TOOLS_FILE));
        assertTrue(engine.fcToolsFileContent(List.of(fc)).contains("ping_api"));
        JsonNode mcp = objectMapper.readTree(files.get("opencode.json")).path("mcp")
                .path("servers")
                .path(OpenCodeAgentEngine.FC_MCP_NAME);
        assertEquals("local", mcp.path("type").asText());
        assertFalse(mcp.path("codemode").asBoolean());
        assertEquals("python3", mcp.path("command").get(0).asText());
        assertEquals(OpenCodeAgentEngine.FC_MCP_SCRIPT, mcp.path("command").get(1).asText());
    }

    private static OpenCodeContextSetting openCodeContext(Integer contextTokens, Integer inputTokens,
                                                          Integer outputTokens, Integer compactionTriggerTokens) {
        OpenCodeContextSetting setting = new OpenCodeContextSetting();
        setting.setContextTokens(contextTokens);
        setting.setInputTokens(inputTokens);
        setting.setOutputTokens(outputTokens);
        setting.setCompactionTriggerTokens(compactionTriggerTokens);
        return setting;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object invokePrivate(Object target, String name, Class<?>[] types, Object... args)
            throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException ex) {
            if (ex.getCause() instanceof RuntimeException re) {
                throw re;
            }
            if (ex.getCause() instanceof Error err) {
                throw err;
            }
            throw ex;
        }
    }
}
