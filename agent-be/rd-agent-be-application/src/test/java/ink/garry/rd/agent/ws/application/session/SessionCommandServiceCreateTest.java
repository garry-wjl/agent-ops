package ink.garry.rd.agent.ws.application.session;

import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel;
import ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannelResolver;
import ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeAgentEngine;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.session.dto.SessionDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentStatus;
import ink.garry.rd.agent.ws.domain.agent.valueobject.CreationMode;
import ink.garry.rd.agent.ws.domain.session.Session;
import ink.garry.rd.agent.ws.domain.session.factory.SessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 创建会话：默认引擎不领沙箱；OpenCode 在提交后异步 prefetch 预热。
 */
@ExtendWith(MockitoExtension.class)
class SessionCommandServiceCreateTest {

    @Mock
    private SessionFactory sessionFactory;
    @Mock
    private AgentQueryService agentQueryService;
    @Mock
    private SandboxPoolService sandboxPoolService;
    @Mock
    private OpenCodeAgentEngine openCodeAgentEngine;
    @Mock
    private EngineRunChannelResolver engineRunChannelResolver;
    @Mock
    private Session session;

    @InjectMocks
    private SessionCommandService sessionCommandService;

    @Test
    void createSession_defaultEngine_doesNotBindSandboxOrPrefetch() {
        AgentDTO agent = publishedAgent("DEFAULT");
        when(agentQueryService.findAgentByNum("AGT1")).thenReturn(agent);
        when(sessionFactory.createSession(
                anyString(), anyString(), nullable(String.class), anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(session);
        when(session.getNum()).thenReturn("SES1");
        when(session.getAgentNum()).thenReturn("AGT1");

        SessionDTO dto = sessionCommandService.createSession("AGT1", null, "t", "u1", "DEBUG_CONSOLE");

        assertEquals("SES1", dto.getNum());
        verify(session).save("u1");
        verify(sandboxPoolService, never()).ensureBound(any(), any(), any());
        verify(sandboxPoolService, never()).ensureBound(any(), any(), any(), any());
        verify(openCodeAgentEngine, never()).prefetchWarmup(any(), anyString(), anyString(), any());
    }

    @Test
    void createSession_openCode_schedulesPrefetchWarmup() {
        AgentDTO agent = publishedAgent("OPENCODE");
        when(agentQueryService.findAgentByNum("AGT1")).thenReturn(agent);
        when(sessionFactory.createSession(
                anyString(), anyString(), nullable(String.class), anyString(), anyString(), anyString(), nullable(String.class)))
                .thenReturn(session);
        when(session.getNum()).thenReturn("SES-OC");
        when(session.getAgentNum()).thenReturn("AGT1");
        // 预热归属通道：HTTP 通道才起 serve
        when(engineRunChannelResolver.resolve(any(), any(), any())).thenReturn(EngineRunChannel.NATIVE_HTTP);

        sessionCommandService.createSession("AGT1", null, "t", "u1", "DEBUG_CONSOLE");

        verify(openCodeAgentEngine).markPrefetching("SES-OC");
        verify(openCodeAgentEngine, timeout(2000))
                .prefetchWarmup(eq(agent), eq("SES-OC"), eq("u1"), eq("WS-1"));
        verify(sandboxPoolService, never()).ensureBound(any(), any(), any());
    }

    private static AgentDTO publishedAgent(String engine) {
        AgentDTO agent = new AgentDTO();
        agent.setNum("AGT1");
        agent.setWorkspaceNum("WS-1");
        agent.setStatus(AgentStatus.PUBLISHED.name());
        agent.setCreationMode(CreationMode.CONFIG.name());
        agent.setCurrentVersionNum("v1.0.0");
        AgentDTO.ConfigSnapshot snap = new AgentDTO.ConfigSnapshot();
        snap.setEngine(engine);
        snap.setModelId("m1");
        agent.setConfigSnapshot(snap);
        return agent;
    }
}
