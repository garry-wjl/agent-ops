package ink.garry.rd.agent.ws.client.sandbox.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Agent 内嵌维护的沙箱规格（只存元数据，不起真实容器）。
 */
@Data
public class SandboxSpecParam {

    /**
     * 是否启用沙箱。
     * <p>{@code false}：当前快照解绑 {@code sandboxRef}；{@code true}/null：按规格 upsert。
     */
    private Boolean enabled;

    /** 展示名；空则自动生成 */
    private String name;

    /**
     * 规格编码：{@code 1C2G} / {@code 2C4G} / {@code 4C8G}。
     * <p>优先使用；为空时按 cpu + memoryMb 精确匹配，仍未匹配则拒绝。
     */
    private String spec;

    /** CPU 核数（兼容字段；传 spec 时以 spec 为准） */
    private BigDecimal cpu;

    /** 内存 MB（兼容字段；传 spec 时以 spec 为准） */
    private Integer memoryMb;

    /** 容器存活分钟 */
    private Integer aliveMinutes;

    /** 最大并发会话实例 */
    private Integer maxConcurrent;

    /** 会话空闲回收等待分钟 */
    private Integer sessionIdleTtlMinutes;

    /**
     * 创建容器时注入的环境变量。
     * <p>key 须匹配 {@code [A-Za-z_][A-Za-z0-9_]*}；最多 50 条。
     */
    private Map<String, String> env;

    /** 备注 */
    private String remark;
}
