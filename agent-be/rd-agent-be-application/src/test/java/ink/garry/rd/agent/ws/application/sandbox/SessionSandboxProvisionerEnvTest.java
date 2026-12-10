package ink.garry.rd.agent.ws.application.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDTO;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDetailDTO;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.redisson.api.RedissonClient;

/**
 * 管理页沙箱静态 env 读取与合并。
 */
class SessionSandboxProvisionerEnvTest {

    private SandboxQueryService sandboxQueryService;
    private SessionSandboxProvisioner provisioner;

    @BeforeEach
    void setUp() {
        sandboxQueryService = mock(SandboxQueryService.class);
        provisioner = new SessionSandboxProvisioner(
                mock(RedissonClient.class),
                mock(SandboxContainerGateway.class),
                mock(SandboxProperties.class),
                mock(SandboxPoolService.class),
                sandboxQueryService);
    }

    @Test
    @DisplayName("无 sandboxRef 时返回空 env")
    void resolveSandboxEnv_emptyWithoutRef() {
        assertThat(provisioner.resolveSandboxEnv(null)).isEmpty();
        assertThat(provisioner.resolveSandboxEnv(AgentDTO.ConfigSnapshot.builder().build())).isEmpty();
    }

    @Test
    @DisplayName("mergeWithSandboxEnv：沙箱垫底，上层同名键覆盖")
    void mergeWithSandboxEnv_overlayWins() {
        AgentDTO.ConfigSnapshot snapshot = AgentDTO.ConfigSnapshot.builder()
                .sandboxRef("SBX1")
                .build();
        Map<String, String> sandboxEnv = new LinkedHashMap<>();
        sandboxEnv.put("QIJIAN_LIVE_API_BASE", "https://from-sandbox.example");
        sandboxEnv.put("QIJIAN_OSS_BUCKET", "due-bucket");
        SandboxDTO sandbox = SandboxDTO.builder().num("SBX1").env(sandboxEnv).build();
        when(sandboxQueryService.getDetail(eq("SBX1")))
                .thenReturn(SandboxDetailDTO.builder().sandbox(sandbox).build());

        Map<String, String> overlay = new LinkedHashMap<>();
        overlay.put("QIJIAN_LIVE_API_BASE", "https://from-header.example");
        overlay.put("IEAI_USER_TOKEN", "tok");

        Map<String, String> merged = provisioner.mergeWithSandboxEnv(snapshot, overlay);

        assertThat(merged)
                .containsEntry("QIJIAN_LIVE_API_BASE", "https://from-header.example")
                .containsEntry("QIJIAN_OSS_BUCKET", "due-bucket")
                .containsEntry("IEAI_USER_TOKEN", "tok");
    }
}
