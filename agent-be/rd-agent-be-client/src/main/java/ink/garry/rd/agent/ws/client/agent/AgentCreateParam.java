package ink.garry.rd.agent.ws.client.agent;

import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxSpecParam;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 创建 Agent 请求参数。
 * <p>
 * 仅 CONFIG（配置模式）走此入口；A2A 模式由后台订阅 Nacos 自动同步产生，
 * 不通过 REST 创建。后端会强制 creationMode = CONFIG，前端无需传该字段。
 */
@Data
public class AgentCreateParam {

    /** Agent 显示名（同 owner 下唯一） */
    @NotBlank(message = "name 不能为空")
    private String name;

    /** 执行引擎 DEFAULT / ACP；历史值 OPENCODE 读时归一为 ACP；空值视为 DEFAULT */
    private String engine;

    /** ACP 引擎画像；仅 engine=ACP 时有意义，空值视为 OPENCODE */
    private String engineProfile;

    /** Agent 描述，用于列表展示与挂载下拉提示 */
    private String description;

    /** 业务标签（可空，CONFIG / A2A 共用） */
    private List<String> tags;

    /** NORMAL / SUPERVISOR / ROUTER（监督者 / 路由 S3 才开放，M2 内固定 NORMAL） */
    @NotBlank(message = "agentType 不能为空")
    private String agentType;

    /** 配置模式 - 关联模型业务编号 num（v4.0：模型管理引用，替代原 model/modelApiKey/modelBaseUrl 手填） */
    private String modelId;

    /** 配置模式 - 系统提示词，作用于全部对话 */
    private String systemPrompt;

    /** 配置模式 - 用户提示词模板，可含占位符 */
    private String userPrompt;

    /** 配置模式 - 采样温度，0.0~2.0 */
    private Double temperature;

    /** 是否启用 Plan 模式；本期仅保存和回显 */
    private Boolean enablePlan;

    /** 最大迭代轮次（ReAct 循环次数），默认 10 */
    private Integer maxIters;

    /** 开启后才把该用户的长期记忆写入数据库；缺省 false */
    private Boolean enableLongTermMemory;

    /** 开启后注册内置表单填写工具 request_user_input；缺省 false。与结构化输出互斥 */
    private Boolean enableUserFormInput;

    /** 开启后最终回复必须符合 jsonSchema；缺省 false */
    private Boolean enableStructuredOutput;

    /** 结构化输出 JSON Schema，根类型必须是 object */
    private Map<String, Object> jsonSchema;

    /** 是否请求深度思考；不传按打开处理 */
    private Boolean enableThinking;

    /** Harness 上下文压缩策略 */
    private CompactionSetting compaction;

    /** OpenCode 上下文窗口与自动压缩配置；空字段沿用 OpenCode 默认值 */
    private OpenCodeContextSetting openCodeContext;

    /** 配置模式 - 挂载 Skill 业务编号列表（多选） */
    private List<String> skillNums;

    /** v4.0 - 挂载工具业务编号列表（原 mcpNums 重命名；含 MCP / FunctionCall，多选） */
    private List<String> toolNums;

    /** 挂载 Skill 的版本引用；新写入优先使用 */
    private List<SkillRefParam> skillRefs;

    /** 挂载工具的版本引用；工具具备版本后按 versionNum 解析 */
    private List<ToolRefParam> toolRefs;

    /** v4.0 - 关联沙箱引用标识（由 sandboxSpec 维护时可不传） */
    private String sandboxRef;

    /**
     * 是否将 Invoke 入站请求头按 {@link #headerEnvMappings} 注入沙箱环境变量。
     * <p>缺省 false。
     */
    private Boolean headerEnvInjectEnabled;

    /** 请求头 → 沙箱环境变量映射。 */
    private List<HeaderEnvMappingParam> headerEnvMappings;

    /** Agent 内嵌沙箱规格；优先于直接传 sandboxRef */
    private SandboxSpecParam sandboxSpec;

    /** 配置模式 - 记忆配置 { shortTermEnabled, longTermEnabled } */
    private Map<String, Object> memoryConfig;

    /** 限流 - 每秒最大调用次数 */
    private Integer qps;

    /** 限流 - 每日预算（元） */
    private Integer dailyBudget;
}
