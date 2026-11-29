package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RDeque;
import org.redisson.api.RedissonClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 池级按模型维度预热：领取、标记、探活。
 */
class OpenCodePoolWarmupServiceTest {

    @Test
    void modelKey_joinsModelIdAndBaseUrl() {
        ModelCredential cred = new ModelCredential("deepseek-v4-flash", "https://api.example.com/v1", "k");
        assertEquals("deepseek-v4-flash|https://api.example.com/v1",
                OpenCodePoolWarmupService.modelKey(cred));
    }

    @Test
    void tryAcquire_returnsNullWhenDisabled() throws Exception {
        OpenCodePoolWarmupService service = new OpenCodePoolWarmupService();
        SandboxProperties props = new SandboxProperties();
        props.setOpencodePoolWarmupEnabled(false);
        setField(service, "sandboxProperties", props);
        assertNull(service.tryAcquire(new ModelCredential("m", "https://x", "k")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void tryAcquire_returnsAliveWarmedInstance() throws Exception {
        OpenCodePoolWarmupService service = new OpenCodePoolWarmupService();
        SandboxProperties props = new SandboxProperties();
        props.setOpencodePoolWarmupEnabled(true);
        props.setOpencodePoolWarmupModelNums(List.of("MDL1"));
        props.setTtlMinutes(10);
        setField(service, "sandboxProperties", props);

        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        String modelKey = OpenCodePoolWarmupService.modelKey(cred);

        RedissonClient redisson = mock(RedissonClient.class);
        RDeque<String> queue = mock(RDeque.class);
        RBucket<String> warmed = mock(RBucket.class);
        doReturn(queue).when(redisson).getDeque(OpenCodePoolWarmupService.POOL_QUEUE_KEY + modelKey);
        doReturn(warmed).when(redisson)
                .getBucket(OpenCodePoolWarmupService.INSTANCE_WARMED_KEY + "inst-1:" + modelKey);
        when(queue.pollFirst()).thenReturn("inst-1");
        when(warmed.get()).thenReturn("1");
        setField(service, "redissonClient", redisson);

        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        when(gateway.isAlive("inst-1")).thenReturn(true);
        setField(service, "sandboxContainerGateway", gateway);

        assertEquals("inst-1", service.tryAcquire(cred));
        verify(gateway).isAlive("inst-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void tryAcquire_dropsDeadInstanceAndReturnsNull() throws Exception {
        OpenCodePoolWarmupService service = new OpenCodePoolWarmupService();
        SandboxProperties props = new SandboxProperties();
        props.setOpencodePoolWarmupEnabled(true);
        props.setOpencodePoolWarmupModelNums(List.of("MDL1"));
        setField(service, "sandboxProperties", props);

        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        String modelKey = OpenCodePoolWarmupService.modelKey(cred);

        RedissonClient redisson = mock(RedissonClient.class);
        RDeque<String> queue = mock(RDeque.class);
        RBucket<String> warmed = mock(RBucket.class);
        doReturn(queue).when(redisson).getDeque(OpenCodePoolWarmupService.POOL_QUEUE_KEY + modelKey);
        doReturn(warmed).when(redisson).getBucket(anyString());
        when(queue.pollFirst()).thenReturn("dead-1", (String) null);
        when(warmed.get()).thenReturn("1");
        setField(service, "redissonClient", redisson);

        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        when(gateway.isAlive("dead-1")).thenReturn(false);
        setField(service, "sandboxContainerGateway", gateway);

        assertNull(service.tryAcquire(cred));
        verify(warmed).delete();
    }

    @Test
    @SuppressWarnings("unchecked")
    void markAndIsInstanceWarmed_roundTrip() throws Exception {
        OpenCodePoolWarmupService service = new OpenCodePoolWarmupService();
        SandboxProperties props = new SandboxProperties();
        props.setTtlMinutes(10);
        setField(service, "sandboxProperties", props);

        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        String modelKey = OpenCodePoolWarmupService.modelKey(cred);
        RedissonClient redisson = mock(RedissonClient.class);
        RBucket<String> bucket = mock(RBucket.class);
        doReturn(bucket).when(redisson)
                .getBucket(OpenCodePoolWarmupService.INSTANCE_WARMED_KEY + "inst-9:" + modelKey);
        when(bucket.get()).thenReturn("1");
        setField(service, "redissonClient", redisson);

        service.markInstanceWarmed("inst-9", cred);
        verify(bucket).set(eq("1"), eq(Duration.ofMinutes(10)));
        assertTrue(service.isInstanceWarmed("inst-9", cred));
        assertFalse(service.isInstanceWarmed("", cred));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
