package ink.garry.rd.agent.ws.application.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

/**
 * 会话沙箱领取锁与失效换绑契约。
 */
class SessionSandboxProvisionerRebindTest {

    private static final String KEY_PREFIX = "acp:sandbox:";

    private RedissonClient redissonClient;
    private SandboxContainerGateway gateway;
    private RBucket<String> bucket;
    private RLock lock;
    private SessionSandboxProvisioner provisioner;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        redissonClient = mock(RedissonClient.class);
        gateway = mock(SandboxContainerGateway.class);
        bucket = mock(RBucket.class);
        lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(5, 60, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(redissonClient.<String>getBucket(anyString())).thenReturn(bucket);

        provisioner = new SessionSandboxProvisioner(
                redissonClient, gateway, new SandboxProperties(),
                mock(SandboxPoolService.class), mock(SandboxQueryService.class));
    }

    @Test
    @DisplayName("领取锁被占用时快速失败，不在无锁状态下重复创建沙箱")
    void ensure_lockUnavailable_throwsBusyWithoutCreating() throws Exception {
        when(lock.tryLock(5, 60, TimeUnit.SECONDS)).thenReturn(false);

        assertThatThrownBy(() -> provisioner.ensure(
                KEY_PREFIX, "SES-BUSY", null, Map.of(), "tpl", null))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("繁忙");

        verify(gateway, never()).createWithTemplate(
                any(), anyInt(), anyInt(), any(), any(), any());
        verify(lock, never()).unlock();
    }

    @Test
    @DisplayName("换绑时清理旧绑定并创建新沙箱")
    void rebind_staleBinding_killsDeletesAndCreatesNew() {
        when(bucket.get()).thenReturn("inst-stale");
        when(gateway.createWithTemplate(
                isNull(), eq(0), eq(10), isNull(), any(), eq("tpl")))
                .thenReturn("inst-new");

        String id = provisioner.rebind(
                KEY_PREFIX, "SES-1", null, Map.of(), "tpl", "inst-stale", null);

        assertThat(id).isEqualTo("inst-new");
        verify(gateway).kill("inst-stale");
        verify(bucket).delete();
        verify(bucket).set("inst-new", Duration.ofMinutes(10));
    }

    @Test
    @DisplayName("锁内发现已被并发换绑到存活实例时直接复用，不重复创建")
    void rebind_concurrentLiveReplacement_reusesExisting() {
        when(bucket.get()).thenReturn("inst-other");
        when(gateway.isAlive("inst-other")).thenReturn(true);

        String id = provisioner.rebind(
                KEY_PREFIX, "SES-1", null, Map.of(), "tpl", "inst-stale", null);

        assertThat(id).isEqualTo("inst-other");
        verify(gateway, never()).kill(anyString());
        verify(bucket, never()).delete();
        verify(gateway, never()).createWithTemplate(
                any(), anyInt(), anyInt(), any(), any(), any());
    }

    @Test
    @DisplayName("探活异常视为不可用")
    void isAlive_probeThrows_returnsFalse() {
        when(gateway.isAlive("inst-1")).thenThrow(new RuntimeException("timeout"));

        assertThat(provisioner.isAlive("inst-1")).isFalse();
    }
}
