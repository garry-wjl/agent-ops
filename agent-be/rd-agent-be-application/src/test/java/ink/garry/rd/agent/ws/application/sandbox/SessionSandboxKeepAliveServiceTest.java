package ink.garry.rd.agent.ws.application.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;

/**
 * 长任务沙箱续期：容器到期时间后移 + 绑定 key 滑动 TTL。
 */
class SessionSandboxKeepAliveServiceTest {

    @Test
    @DisplayName("默认续期窗口与 TTL 对齐为 10 分钟")
    void defaults_matchTenMinuteIdleWindow() {
        SandboxProperties properties = new SandboxProperties();

        assertEquals(10L, properties.getTtlMinutes());
        assertEquals(10, properties.getRenewalMinutes());
    }

    @Test
    @DisplayName("续期容器并滑动 Redis 绑定 TTL")
    void renewOnce_extendsContainerAndBinding() {
        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        RedissonClient redissonClient = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBucket<Object> bucket = mock(RBucket.class);
        when(redissonClient.<Object>getBucket("k")).thenReturn(bucket);

        SandboxProperties properties = new SandboxProperties();
        properties.setRenewalMinutes(90);
        properties.setTtlMinutes(30);

        SessionSandboxKeepAliveService service =
                new SessionSandboxKeepAliveService(gateway, properties, redissonClient);
        service.renewOnce("k", "ins1");

        verify(gateway).renew("ins1", 90);
        verify(bucket).expire(Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("容器续期失败时不再刷新绑定，避免掩盖死亡实例")
    void renewOnce_skipsBindingWhenContainerRenewFails() {
        SandboxContainerGateway gateway = mock(SandboxContainerGateway.class);
        RedissonClient redissonClient = mock(RedissonClient.class);
        doThrow(new IllegalStateException("dead")).when(gateway).renew("ins1", 10);

        SessionSandboxKeepAliveService service =
                new SessionSandboxKeepAliveService(gateway, new SandboxProperties(), redissonClient);
        service.renewOnce("k", "ins1");

        verify(redissonClient, never()).getBucket("k");
    }
}