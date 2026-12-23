package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.SandboxQueryService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import reactor.core.publisher.FluxSink;

/**
 * OpenCode 沙箱失效换绑与重试前置条件契约。
 */
class OpenCodeAgentEngineRebindTest {

    private static final ModelCredential CREDENTIAL =
            new ModelCredential("model-1", "https://api.example.com", "key");

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("换绑时旧绑定等于失效实例：清理旧实例并创建新沙箱")
    void rebindSandbox_stale_killsDeletesAndCreates() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        RedissonClient redisson = mock(RedissonClient.class);
        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        OpenCodePoolWarmupService poolWarmup = mock(OpenCodePoolWarmupService.class);
        RBucket<String> bucket = mock(RBucket.class);
        when(redisson.<String>getBucket("opencode:sandbox:SES1")).thenReturn(bucket);
        when(bucket.get()).thenReturn("inst-stale");
        when(gateway.createWithTemplate(isNull(), eq(0), eq(10), isNull(), anyMap(), eq("opencode")))
                .thenReturn("inst-new");

        setField(engine, "redissonClient", redisson);
        setField(engine, "sandboxContainerGateway", gateway);
        setField(engine, "poolWarmupService", poolWarmup);
        setField(engine, "sandboxProperties", new SandboxProperties());
        setField(engine, "sandboxQueryService", mock(SandboxQueryService.class));

        String id = invokeRebind(engine, "SES1", null, Map.of(), CREDENTIAL, "inst-stale");

        assertThat(id).isEqualTo("inst-new");
        verify(gateway).kill("inst-stale");
        verify(bucket).delete();
        verify(bucket).set(eq("inst-new"), any(java.time.Duration.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("换绑时发现并发方已换到存活实例：直接复用，不重复创建")
    void rebindSandbox_concurrentLiveBinding_reusesWithoutCreate() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        RedissonClient redisson = mock(RedissonClient.class);
        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        RBucket<String> bucket = mock(RBucket.class);
        when(redisson.<String>getBucket("opencode:sandbox:SES1")).thenReturn(bucket);
        when(bucket.get()).thenReturn("inst-other");
        when(gateway.isAlive("inst-other")).thenReturn(true);

        setField(engine, "redissonClient", redisson);
        setField(engine, "sandboxContainerGateway", gateway);
        setField(engine, "poolWarmupService", mock(OpenCodePoolWarmupService.class));
        setField(engine, "sandboxProperties", new SandboxProperties());
        setField(engine, "sandboxQueryService", mock(SandboxQueryService.class));

        String id = invokeRebind(engine, "SES1", null, Map.of(), CREDENTIAL, "inst-stale");

        assertThat(id).isEqualTo("inst-other");
        verify(gateway, never()).kill(anyString());
        verify(bucket, never()).delete();
        verify(gateway, never()).createWithTemplate(
                any(), anyInt(), anyInt(), any(), anyMap(), anyString());
    }

    @Test
    @DisplayName("可见输出到达后标记 outputEmitted=true，重试不再触发")
    void readEventStream_visibleLine_marksOutputEmitted() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        OpenSandboxExecBridge execBridge = mock(OpenSandboxExecBridge.class);
        setField(engine, "execBridge", execBridge);
        setField(engine, "sandboxProperties", new SandboxProperties());
        setField(engine, "sessionSandboxProvisioner", mock(SessionSandboxProvisioner.class));
        doAnswer(invocation -> {
            Consumer<String> cb = invocation.getArgument(5);
            cb.accept("T\t\"hello\"\nZ\n");
            return null;
        }).when(execBridge).execStreaming(
                eq("inst-1"), eq("SES1"), anyMap(), anyLong(), anyString(), any());

        AtomicBoolean outputEmitted = new AtomicBoolean(false);
        OpenCodeAgentEngine.TurnStream turn = invokeReadEventStream(engine, outputEmitted);

        assertThat(turn.text()).isEqualTo("hello");
        assertThat(outputEmitted.get()).isTrue();
    }

    @Test
    @DisplayName("执行流在无任何可见输出前异常时保持 outputEmitted=false，允许引擎重试")
    void readEventStream_failureBeforeOutput_keepsOutputEmittedFalse() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        OpenSandboxExecBridge execBridge = mock(OpenSandboxExecBridge.class);
        setField(engine, "execBridge", execBridge);
        setField(engine, "sandboxProperties", new SandboxProperties());
        setField(engine, "sessionSandboxProvisioner", mock(SessionSandboxProvisioner.class));
        doThrow(new RuntimeException("HTTP 410 gone")).when(execBridge).execStreaming(
                eq("inst-1"), eq("SES1"), anyMap(), anyLong(), anyString(), any());

        AtomicBoolean outputEmitted = new AtomicBoolean(false);
        assertThatThrownBy(() -> invokeReadEventStream(engine, outputEmitted))
                .isInstanceOf(Exception.class);
        assertThat(outputEmitted.get()).isFalse();
    }

    private static String invokeRebind(OpenCodeAgentEngine engine, String sessionNum,
                                       AgentDTO.ConfigSnapshot snapshot, Map<String, String> env,
                                       ModelCredential credential, String staleId) throws Exception {
        Method method = OpenCodeAgentEngine.class.getDeclaredMethod("rebindSandbox",
                String.class, AgentDTO.ConfigSnapshot.class, Map.class, ModelCredential.class,
                OpenCodeAgentEngine.TimingCtx.class, String.class);
        method.setAccessible(true);
        return (String) method.invoke(engine, sessionNum, snapshot, env, credential,
                new OpenCodeAgentEngine.TimingCtx(sessionNum, "RUN1"), staleId);
    }

    @SuppressWarnings("unchecked")
    private static OpenCodeAgentEngine.TurnStream invokeReadEventStream(
            OpenCodeAgentEngine engine, AtomicBoolean outputEmitted) throws Exception {
        Method method = OpenCodeAgentEngine.class.getDeclaredMethod("readEventStream",
                String.class, String.class, String.class, Map.class, String.class, String.class,
                boolean.class, boolean.class, FluxSink.class,
                OpenCodeAgentEngine.TimingCtx.class, AtomicBoolean.class);
        method.setAccessible(true);
        try {
            return (OpenCodeAgentEngine.TurnStream) method.invoke(engine, "inst-1", "SES1", "RUN1",
                    Map.of(), "/workspace", "agent", true, false, mock(FluxSink.class),
                    new OpenCodeAgentEngine.TimingCtx("SES1", "RUN1"), outputEmitted);
        } catch (InvocationTargetException ex) {
            throw ex.getCause() instanceof Exception cause ? cause : ex;
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
