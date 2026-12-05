package ink.garry.rd.agent.ws.domain.agent.valueobject;

/**
 * ACP 引擎画像：区分同一 ACP 协议下的不同 CLI 智能体。
 * <p>
 * 新增引擎只允许在本枚举加值，并补充配置与能力声明，不修改领域模型与运行面。
 * 各取值的实际能力见 {@link EngineCapabilityCatalog}。
 */
public enum AcpEngineProfile {

    /** OpenCode */
    OPENCODE,

    /** CodeBuddy（WorkBuddy Code CLI） */
    CODEBUDDY,

    /** Qwen Code */
    QWEN_CODE,

    /** Claude Code */
    CLAUDE_CODE;

    /** 未指定 profile 时的兜底值，与历史数据保持一致 */
    public static final AcpEngineProfile FALLBACK = OPENCODE;

    /**
     * 解析配置中的 profile。
     *
     * @param raw   配置值，可空
     * @param engine 引擎类型；默认引擎不持有 profile
     * @return 引擎为默认时返回 {@code null}；其余情况返回解析结果或兜底值
     */
    public static AcpEngineProfile fromNullable(String raw, AgentEngine engine) {
        if (engine == null || engine == AgentEngine.DEFAULT) {
            return null;
        }
        if (raw == null || raw.isBlank()) {
            return FALLBACK;
        }
        String value = raw.trim().toUpperCase();
        for (AcpEngineProfile candidate : values()) {
            if (candidate.name().equals(value)) {
                return candidate;
            }
        }
        return FALLBACK;
    }
}
