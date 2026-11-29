package ink.garry.rd.agent.ws.domain.agent.valueobject;

/**
 * Agent 执行引擎。空值视为默认引擎。
 */
public enum AgentEngine {

    /** 现有 Harness 运行时 */
    DEFAULT,

    /** 沙箱内的 OpenCode */
    OPENCODE;

    /**
     * @param raw 配置中的引擎名，可空
     * @return 识别到的引擎；空值为默认引擎
     */
    public static AgentEngine fromNullable(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT;
        }
        return AgentEngine.valueOf(raw.trim());
    }
}
