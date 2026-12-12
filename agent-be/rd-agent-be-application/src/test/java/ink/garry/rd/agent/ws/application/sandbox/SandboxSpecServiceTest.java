package ink.garry.rd.agent.ws.application.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ink.garry.rd.agent.ws.client.sandbox.constant.SandboxSpecPreset;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxSpecParam;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Agent 沙箱三档规格解析。
 */
class SandboxSpecServiceTest {

    @Test
    @DisplayName("spec 编码优先，并校验 cpu/memory 一致性")
    void resolvePreset_byCode() {
        SandboxSpecParam param = new SandboxSpecParam();
        param.setSpec("1C2G");
        param.setCpu(BigDecimal.ONE);
        param.setMemoryMb(2048);

        assertThat(SandboxSpecService.resolvePreset(param)).isEqualTo(SandboxSpecPreset.ONE_C_TWO_G);

        param.setCpu(new BigDecimal("2"));
        assertThatThrownBy(() -> SandboxSpecService.resolvePreset(param))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("CPU 不一致");
    }

    @Test
    @DisplayName("未传 spec 时按 cpu/memory 精确匹配")
    void resolvePreset_byCpuMemory() {
        SandboxSpecParam param = new SandboxSpecParam();
        param.setCpu(new BigDecimal("4"));
        param.setMemoryMb(8192);

        assertThat(SandboxSpecService.resolvePreset(param)).isEqualTo(SandboxSpecPreset.FOUR_C_EIGHT_G);
    }

    @Test
    @DisplayName("旧默认 0.5C/1024MB 或空规格映射到 2C4G")
    void resolvePreset_legacyDefault() {
        SandboxSpecParam legacy = new SandboxSpecParam();
        legacy.setCpu(new BigDecimal("0.5"));
        legacy.setMemoryMb(1024);
        assertThat(SandboxSpecService.resolvePreset(legacy)).isEqualTo(SandboxSpecPreset.TWO_C_FOUR_G);

        SandboxSpecParam empty = new SandboxSpecParam();
        assertThat(SandboxSpecService.resolvePreset(empty)).isEqualTo(SandboxSpecPreset.TWO_C_FOUR_G);
    }

    @Test
    @DisplayName("非三档规格与未知编码拒绝")
    void resolvePreset_rejectsUnknown() {
        SandboxSpecParam unknownPair = new SandboxSpecParam();
        unknownPair.setCpu(new BigDecimal("0.5"));
        unknownPair.setMemoryMb(2048);
        assertThatThrownBy(() -> SandboxSpecService.resolvePreset(unknownPair))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("仅支持 1C2G / 2C4G / 4C8G");

        SandboxSpecParam unknownCode = new SandboxSpecParam();
        unknownCode.setSpec("8C16G");
        assertThatThrownBy(() -> SandboxSpecService.resolvePreset(unknownCode))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("未知规格");
    }
}
