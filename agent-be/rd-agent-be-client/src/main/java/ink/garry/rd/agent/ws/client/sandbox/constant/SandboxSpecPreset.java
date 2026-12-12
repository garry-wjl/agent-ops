package ink.garry.rd.agent.ws.client.sandbox.constant;

import java.math.BigDecimal;

/**
 * Agent 沙箱规格预设：仅支持 1C2G / 2C4G / 4C8G 三档，一档对应一个沙箱模板。
 */
public enum SandboxSpecPreset {

    /** 1 核 2 GB。 */
    ONE_C_TWO_G("1C2G", "1核2G", new BigDecimal("1"), 2048),
    /** 2 核 4 GB。 */
    TWO_C_FOUR_G("2C4G", "2核4G", new BigDecimal("2"), 4096),
    /** 4 核 8 GB。 */
    FOUR_C_EIGHT_G("4C8G", "4核8G", new BigDecimal("4"), 8192);

    private final String code;
    private final String label;
    private final BigDecimal cpu;
    private final int memoryMb;

    SandboxSpecPreset(String code, String label, BigDecimal cpu, int memoryMb) {
        this.code = code;
        this.label = label;
        this.cpu = cpu;
        this.memoryMb = memoryMb;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    public BigDecimal getCpu() {
        return cpu;
    }

    public int getMemoryMb() {
        return memoryMb;
    }

    /**
     * 按规格编码解析；空 / 未知编码返回 {@code null}。
     */
    public static SandboxSpecPreset fromCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        String normalized = code.trim();
        for (SandboxSpecPreset preset : values()) {
            if (preset.code.equalsIgnoreCase(normalized)) {
                return preset;
            }
        }
        return null;
    }

    /**
     * 按 CPU / 内存精确匹配；不匹配返回 {@code null}。
     */
    public static SandboxSpecPreset fromCpuMemory(BigDecimal cpu, Integer memoryMb) {
        if (cpu == null || memoryMb == null || memoryMb <= 0) {
            return null;
        }
        for (SandboxSpecPreset preset : values()) {
            if (preset.cpu.compareTo(cpu) == 0 && preset.memoryMb == memoryMb) {
                return preset;
            }
        }
        return null;
    }
}
