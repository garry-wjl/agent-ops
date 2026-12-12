package ink.garry.rd.agent.ws.application.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDTO;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDetailDTO;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;

/**
 * 会话沙箱按三档规格选择不同模板。
 */
class SessionSandboxProvisionerTemplateTest {

    private SandboxContainerGateway gateway;
    private SandboxProperties properties;
    private SandboxQueryService sandboxQueryService;
    private SessionSandboxProvisioner provisioner;

    private ArgumentCaptor<BigDecimal> cpuCaptor;
    private ArgumentCaptor<Integer> memoryCaptor;
    private ArgumentCaptor<String> templateCaptor;

    @BeforeEach
    void setUp() throws Exception {
        RedissonClient redissonClient = mock(RedissonClient.class);
        gateway = mock(SandboxContainerGateway.class);
        properties = new SandboxProperties();
        sandboxQueryService = mock(SandboxQueryService.class);
        provisioner = new SessionSandboxProvisioner(
                redissonClient, gateway, properties, mock(SandboxPoolService.class), sandboxQueryService);

        RLock lock = mock(RLock.class);
        when(redissonClient.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(anyLong(), anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);

        RBucket<String> bucket = mock(RBucket.class);
        when(redissonClient.<String>getBucket(anyString())).thenReturn(bucket);
        when(bucket.get()).thenReturn(null);

        when(gateway.createWithTemplate(any(), anyInt(), anyInt(), any(), any(), any()))
                .thenReturn("SBX-NEW");

        cpuCaptor = ArgumentCaptor.forClass(BigDecimal.class);
        memoryCaptor = ArgumentCaptor.forClass(Integer.class);
        templateCaptor = ArgumentCaptor.forClass(String.class);
    }

    @Test
    @DisplayName("1C2G 使用 template-1c2g")
    void oneCTwoGUsesPresetTemplate() {
        assertThat(ensure("1", 2048, "fallback-template")).isEqualTo("opencode-1c2g");
    }

    @Test
    @DisplayName("2C4G 使用 template-2c4g")
    void twoCFourGUsesPresetTemplate() {
        assertThat(ensure("2", 4096, "fallback-template")).isEqualTo("opencode-2c4g");
    }

    @Test
    @DisplayName("4C8G 使用 template-4c8g")
    void fourCEightGUsesPresetTemplate() {
        assertThat(ensure("4", 8192, "fallback-template")).isEqualTo("opencode-4c8g");
    }

    @Test
    @DisplayName("预设模板未配置时回退调用方默认模板")
    void blankPresetFallsBack() {
        properties.setTemplate2c4g("");
        assertThat(ensure("2", 4096, "fallback-template")).isEqualTo("fallback-template");
    }

    @Test
    @DisplayName("旧默认 0.5C/1024MB 不传规格，沿用调用方模板")
    void legacyDefaultUsesCallerTemplate() {
        AgentDTO.ConfigSnapshot snapshot = stubSandbox(new BigDecimal("0.5"), 1024);

        provisioner.ensure("acp:sandbox:", "SESS-LEGACY", snapshot, Map.of(), "opencode-v242", null);

        verify(gateway).createWithTemplate(
                isNull(), eq(0), eq(10), isNull(), any(), eq("opencode-v242"));
    }

    @Test
    @DisplayName("预设模板创建失败时直接报错，不降级到默认规格")
    void presetTemplateFailureDoesNotFallback() {
        when(gateway.createWithTemplate(any(), anyInt(), anyInt(), any(), any(), any()))
                .thenThrow(new RuntimeException("template missing"));
        AgentDTO.ConfigSnapshot snapshot = stubSandbox(new BigDecimal("1"), 2048);

        assertThatThrownBy(() -> provisioner.ensure(
                "acp:sandbox:", "SESS-FAIL", snapshot, Map.of(), "opencode-v242", null))
                .isInstanceOf(BusinessException.class);

        verify(gateway, times(1))
                .createWithTemplate(any(), anyInt(), anyInt(), any(), any(), any());
    }

    private String ensure(String cpu, int memoryMb, String fallbackTemplate) {
        AgentDTO.ConfigSnapshot snapshot = stubSandbox(new BigDecimal(cpu), memoryMb);
        provisioner.ensure("acp:sandbox:", "SESS-" + cpu + "-" + memoryMb,
                snapshot, Map.of(), fallbackTemplate, null);

        verify(gateway).createWithTemplate(
                cpuCaptor.capture(), memoryCaptor.capture(), eq(10), isNull(), any(),
                templateCaptor.capture());
        assertThat(cpuCaptor.getValue()).isEqualByComparingTo(cpu);
        assertThat(memoryCaptor.getValue()).isEqualTo(memoryMb);
        return templateCaptor.getValue();
    }

    private AgentDTO.ConfigSnapshot stubSandbox(BigDecimal cpu, int memoryMb) {
        AgentDTO.ConfigSnapshot snapshot = AgentDTO.ConfigSnapshot.builder()
                .sandboxRef("SBX1")
                .build();
        SandboxDTO sandbox = SandboxDTO.builder()
                .num("SBX1")
                .cpu(cpu)
                .memoryMb(memoryMb)
                .build();
        when(sandboxQueryService.getDetail(eq("SBX1")))
                .thenReturn(SandboxDetailDTO.builder().sandbox(sandbox).build());
        return snapshot;
    }
}
