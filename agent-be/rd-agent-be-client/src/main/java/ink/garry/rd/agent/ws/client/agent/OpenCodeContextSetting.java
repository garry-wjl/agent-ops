package ink.garry.rd.agent.ws.client.agent;

import lombok.Data;

/**
 * OpenCode 上下文窗口与自动压缩配置（创建 / 编辑 Agent 入参与快照回显共用）。
 * <p>
 * 空字段不写入 opencode.json，由 OpenCode 使用自身默认值。
 */
@Data
public class OpenCodeContextSetting {

    /** 模型最大上下文窗口，对应 limit.context */
    private Integer contextTokens;

    /** 模型最大输入窗口，对应 limit.input */
    private Integer inputTokens;

    /** 模型最大输出窗口，对应 limit.output */
    private Integer outputTokens;

    /** 自动压缩触发点（tokens） */
    private Integer compactionTriggerTokens;
}
