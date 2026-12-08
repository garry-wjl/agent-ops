package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.tool.dto.ToolDTO;
import ink.garry.rd.agent.ws.domain.session.Session;
import ink.garry.rd.agent.ws.domain.session.repository.SessionRepository;
import ink.garry.rd.agent.ws.domain.tool.valueobject.CreationMode;
import ink.garry.rd.agent.ws.domain.tool.valueobject.ToolType;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OpenCode 工具桥：会话校验、未绑定拒绝、成功执行。
 */
class OpenCodeToolBridgeServiceTest {

    private OpenCodeToolBridgeService service;
    private AgentQueryService agentQueryService;
    private SessionRepository sessionRepository;
    private ToolQueryService toolQueryService;
    private ToolRunnerFactory toolRunnerFactory;
    private RedissonClient redissonClient;
    private SandboxProperties sandboxProperties;

    @BeforeEach
    void setUp() throws Exception {
        service = new OpenCodeToolBridgeService();
        agentQueryService = mock(AgentQueryService.class);
        sessionRepository = mock(SessionRepository.class);
        toolQueryService = mock(ToolQueryService.class);
        toolRunnerFactory = mock(ToolRunnerFactory.class);
        redissonClient = mock(RedissonClient.class);
        sandboxProperties = new SandboxProperties();
        sandboxProperties.setTtlMinutes(30);

        setField(service, "agentQueryService", agentQueryService);
        setField(service, "sessionRepository", sessionRepository);
        setField(service, "toolQueryService", toolQueryService);
        setField(service, "toolRunnerFactory", toolRunnerFactory);
        setField(service, "redissonClient", redissonClient);
        setField(service, "sandboxProperties", sandboxProperties);

        @SuppressWarnings("unchecked")
        RBucket<String> bucket = mock(RBucket.class);
        when(redissonClient.<String>getBucket(anyString())).thenReturn(bucket);
        when(bucket.get()).thenReturn(null);
    }

    @Test
    void execute_rejectsBlankParams() {
        assertThrows(BusinessException.class, () -> service.execute(" ", "r1", "t", Map.of()));
        assertThrows(BusinessException.class, () -> service.execute("SES", "r1", " ", Map.of()));
    }

    @Test
    void execute_rejectsRequestUserInput() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.execute("SES", "r1", "request_user_input", Map.of()));
        assertTrue(ex.getMessage().contains("form"));
    }

    @Test
    void execute_rejectsNonAcpSession() {
        when(sessionRepository.findByNum("SES")).thenReturn(session("SES", "AGT1", "V1"));
        when(agentQueryService.loadAgentForDebug("AGT1", "V1")).thenReturn(AgentDTO.builder()
                .configSnapshot(AgentDTO.ConfigSnapshot.builder().engine("DEFAULT").build())
                .build());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.execute("SES", "r1", "ping", Map.of()));
        assertTrue(ex.getMessage().contains("ACP"));
    }

    @Test
    void execute_rejectsUnboundTool() {
        when(sessionRepository.findByNum("SES")).thenReturn(session("SES", "AGT1", "V1"));
        when(agentQueryService.loadAgentForDebug("AGT1", "V1")).thenReturn(AgentDTO.builder()
                .configSnapshot(AgentDTO.ConfigSnapshot.builder()
                        .engine("OPENCODE")
                        .toolNums(List.of("TOOL1"))
                        .build())
                .build());
        when(toolQueryService.findByNum("TOOL1")).thenReturn(ToolDTO.builder()
                .num("TOOL1")
                .type(ToolType.FUNCTION_CALL.name())
                .build());
        when(toolRunnerFactory.buildTools(any(ToolDTO.class), anyMap(), anyMap())).thenReturn(List.of());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.execute("SES", "r1", "missing_fn", Map.of("a", 1)));
        assertTrue(ex.getMessage().contains("未绑定"));
    }

    @Test
    void execute_callsBoundToolWithInboundHeaders() {
        when(sessionRepository.findByNum("SES")).thenReturn(session("SES", "AGT1", "V1"));
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .engine("OPENCODE")
                .toolNums(List.of("TOOL1"))
                .build();
        when(agentQueryService.loadAgentForDebug("AGT1", "V1")).thenReturn(AgentDTO.builder()
                .configSnapshot(snap)
                .build());

        @SuppressWarnings("unchecked")
        RBucket<String> bucket = mock(RBucket.class);
        when(redissonClient.<String>getBucket(OpenCodeToolBridgeService.INBOUND_HEADERS_KEY + "SES"))
                .thenReturn(bucket);
        when(bucket.get()).thenReturn("{\"X-Auth\":\"h1\"}");

        when(toolQueryService.findByNum("TOOL1")).thenReturn(ToolDTO.builder()
                .num("TOOL1")
                .type(ToolType.FUNCTION_CALL.name())
                .build());

        AgentTool tool = mock(AgentTool.class);
        when(tool.getName()).thenReturn("ping_api");
        when(tool.callAsync(any(ToolCallParam.class)))
                .thenReturn(Mono.just(ToolResultBlock.of(
                        io.agentscope.core.message.TextBlock.builder().text("pong").build())));
        when(toolRunnerFactory.buildTools(any(ToolDTO.class), anyMap(), anyMap())).thenReturn(List.of(tool));

        String content = service.execute("SES", "run-1", "ping_api", Map.of("q", "1"));
        assertEquals("pong", content);
        verify(toolRunnerFactory).buildTools(any(ToolDTO.class), anyMap(), anyMap());
        verify(tool).callAsync(any(ToolCallParam.class));
    }

    @Test
    void fcToolsJson_listsBoundFunctionTools() {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .engine("OPENCODE")
                .toolNums(List.of("TOOL1"))
                .build();
        when(toolQueryService.findByNum("TOOL1")).thenReturn(ToolDTO.builder()
                .num("TOOL1")
                .type(ToolType.FUNCTION_CALL.name())
                .build());

        AgentTool tool = mock(AgentTool.class);
        when(tool.getName()).thenReturn("ping_api");
        when(tool.getDescription()).thenReturn("ping");
        when(tool.getParameters()).thenReturn(Map.of("type", "object"));
        when(toolRunnerFactory.buildTools(any(ToolDTO.class), anyMap(), anyMap())).thenReturn(List.of(tool));

        String json = service.fcToolsJson(snap, Map.of());

        assertTrue(json.contains("ping_api"));
        assertTrue(json.contains("\"parameters\""));
    }

    @Test
    void fcToolsJson_emptyWhenNoFunctionCallTools() {
        AgentDTO.ConfigSnapshot snap = AgentDTO.ConfigSnapshot.builder()
                .engine("OPENCODE")
                .toolNums(List.of("TOOL1"))
                .build();
        when(toolQueryService.findByNum("TOOL1")).thenReturn(ToolDTO.builder()
                .num("TOOL1")
                .type(ToolType.FUNCTION_CALL.name())
                .build());
        when(toolRunnerFactory.buildTools(any(ToolDTO.class), anyMap(), anyMap())).thenReturn(List.of());

        assertTrue(service.fcToolsJson(snap, Map.of()).isEmpty());
    }

    @Test
    void isRemoteMcp_onlyRemoteMcpType() {
        assertTrue(OpenCodeToolBridgeService.isRemoteMcp(ToolDTO.builder()
                .type(ToolType.MCP.name())
                .creationMode(CreationMode.REMOTE.name())
                .build()));
        assertTrue(!OpenCodeToolBridgeService.isRemoteMcp(ToolDTO.builder()
                .type(ToolType.FUNCTION_CALL.name())
                .build()));
    }

    private static Session session(String num, String agentNum, String version) {
        Session s = new Session();
        s.setNum(num);
        s.setAgentNum(agentNum);
        s.setAgentVersionNum(version);
        return s;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
