package ink.garry.rd.agent.ws.domain.agent.valueobject;

/**
 * Agent 执行引擎。
 * <p>
 * 收敛为两类：进程内的默认引擎（Harness）与沙箱内通过 ACP 协议驱动的外部 CLI 智能体。
 * 具体是哪一个 CLI（OpenCode / CodeBuddy / Qwen Code / Claude Code）由
 * {@link AcpEngineProfile} 表达，不再作为引擎枚举取值，避免每接一个引擎就改动引擎语义。
 * <p>
 * 历史数据中的 {@code engine="OPENCODE"} 由 {@link #fromLegacy(String)} 归一为
 * {@code ACP + OPENCODE}，读时转换、写时双写。
 */
public enum AgentEngine {

    /** 进程内 Harness 运行时 */
    DEFAULT,

    /** 沙箱内 ACP 智能体，具体 CLI 由 profile 决定 */
    ACP,

    /**
     * 历史取值，仅用于反序列化兼容，禁止在业务代码中写入。
     * <p>
     * 存量数据里 {@code engine="OPENCODE"} 必须先能被解析，否则读取旧版本会直接失败。
     * 运行时一律通过 {@link #canonical()} 归一为 {@link #ACP}，
     * 写入时由 {@link #fromLegacy(String)} 转成 {@link #ACP}。
     *
     * @deprecated 使用 {@link #ACP} 配合 {@code AcpEngineProfile#OPENCODE}
     */
    @Deprecated
    OPENCODE;

    /**
     * 读取配置中的引擎名，兼容历史取值。
     * <p>
     * 历史值 {@code OPENCODE} 归一为 {@link #ACP}，具体 profile 由调用方按
     * {@link AcpEngineProfile#OPENCODE} 兜底。
     *
     * @param raw 配置中的引擎名，可空
     * @return 识别到的引擎；空值为默认引擎；无法识别的值降级为默认引擎并告警
     */
    public static AgentEngine fromLegacy(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT;
        }
        String value = raw.trim().toUpperCase();
        if (LEGACY_OPENCODE.equals(value)) {
            return ACP;
        }
        for (AgentEngine engine : values()) {
            if (engine.name().equals(value)) {
                return engine;
            }
        }
        // 灰度期不因单个未知枚举值打断整条链路，降级为默认引擎并告警
        LOGGER.log(System.Logger.Level.WARNING, "[agent-engine] 未知引擎 " + raw + "，按默认引擎处理");
        return DEFAULT;
    }

    /**
     * 归一：历史取值 OPENCODE 视为 ACP。
     *
     * @return 归一后的引擎
     */
    public AgentEngine canonical() {
        return this == OPENCODE ? ACP : this;
    }

    /**
     * 判断配置值是否为历史写法 OPENCODE。
     *
     * @param raw 配置中的引擎名
     * @return 是否为历史 OpenCode 写法
     */
    public static boolean isLegacyOpenCode(String raw) {
        return raw != null && LEGACY_OPENCODE.equalsIgnoreCase(raw.trim());
    }

    private static final System.Logger LOGGER = System.getLogger(AgentEngine.class.getName());
    private static final String LEGACY_OPENCODE = "OPENCODE";

    /**
     * 兼容旧调用方。语义与 {@link #fromLegacy(String)} 一致，不再抛异常。
     *
     * @param raw 配置中的引擎名，可空
     * @return 识别到的引擎
     */
    public static AgentEngine fromNullable(String raw) {
        return fromLegacy(raw);
    }
}
