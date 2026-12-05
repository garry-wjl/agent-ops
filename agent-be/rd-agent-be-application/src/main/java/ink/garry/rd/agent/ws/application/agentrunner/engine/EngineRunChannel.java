package ink.garry.rd.agent.ws.application.agentrunner.engine;

/**
 * 一轮运行的通道。
 * <p>
 * 通道由引擎画像的声明表决定，不按引擎名硬编码：某个能力只能在引擎私有接口上实现时，
 * 就在配置里把该能力声明为 {@link #NATIVE_HTTP}，整轮改走私有通道。
 */
public enum EngineRunChannel {

    /** 容器内 ACP 桥 */
    ACP,

    /** 引擎私有 HTTP 接口（本期仅 OpenCode 的结构化输出使用） */
    NATIVE_HTTP
}
