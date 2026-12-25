package ink.garry.rd.agent.ws.domain.agent.valueobject;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * OpenCode 上下文窗口与自动压缩配置。
 * <p>
 * 各字段为空表示不写入 opencode.json，由 OpenCode 使用自身默认值：
 * context=200000、input 跟随 context、output=32000、自动压缩保留 buffer=max(窗口 15%, 16000)。
 */
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class OpenCodeContextConfig {

    public static final int DEFAULT_CONTEXT_TOKENS = 200_000;
    public static final int DEFAULT_OUTPUT_TOKENS = 32_000;

    /** 模型最大上下文窗口，对应 limit.context；空则 OpenCode 默认 200000 */
    private Integer contextTokens;

    /** 模型最大输入窗口，对应 limit.input；空则跟随 context */
    private Integer inputTokens;

    /** 模型最大输出窗口，对应 limit.output；空则 OpenCode 默认 32000 */
    private Integer outputTokens;

    /** 自动压缩触发点（tokens）；空则使用 OpenCode 默认 buffer 计算 */
    private Integer compactionTriggerTokens;

    public boolean isEmpty() {
        return contextTokens == null && inputTokens == null
                && outputTokens == null && compactionTriggerTokens == null;
    }

    /**
     * 归一：全空视为未配置；非空时校验字段合法性。
     *
     * @param raw 原始配置
     * @return 归一后的配置；未配置返回 null
     * @throws IllegalArgumentException 字段非法时
     */
    public static OpenCodeContextConfig normalize(OpenCodeContextConfig raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        raw.validate();
        return raw;
    }

    /**
     * 按 OpenCode 规则计算有效输入窗口：input 与 context 同时存在时取较小值。
     *
     * @param contextTokens 配置的上下文窗口，可空
     * @param inputTokens 配置的输入窗口，可空
     * @return 有效输入窗口（tokens）
     */
    public static int effectiveInputWindowTokens(Integer contextTokens, Integer inputTokens) {
        int context = contextTokens != null ? contextTokens : DEFAULT_CONTEXT_TOKENS;
        return inputTokens != null ? Math.min(inputTokens, context) : context;
    }

    public int effectiveInputWindowTokens() {
        return effectiveInputWindowTokens(contextTokens, inputTokens);
    }

    private void validate() {
        requirePositive(contextTokens, "上下文窗口");
        requirePositive(inputTokens, "输入窗口");
        requirePositive(outputTokens, "输出上限");
        requirePositive(compactionTriggerTokens, "自动压缩触发点");
        if (compactionTriggerTokens != null) {
            int window = effectiveInputWindowTokens();
            if (compactionTriggerTokens >= window) {
                throw new IllegalArgumentException("OpenCode 自动压缩触发点必须小于有效输入窗口 "
                        + window + " tokens");
            }
        }
    }

    private static void requirePositive(Integer value, String label) {
        if (value != null && value <= 0) {
            throw new IllegalArgumentException("OpenCode " + label + "必须大于 0");
        }
    }
}
