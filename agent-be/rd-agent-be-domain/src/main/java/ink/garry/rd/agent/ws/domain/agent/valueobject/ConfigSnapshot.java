package ink.garry.rd.agent.ws.domain.agent.valueobject;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;
import java.util.Map;

/**
 * Agent 配置快照值对象（不可变）。
 * <p>
 * <b>仅 CONFIG 模式 Agent 写入此值对象</b>；A2A Agent 不参与版本化，永远不会
 * 持久化 ConfigSnapshot。由 facade 层 AgentVersion 序列化为 JSON 落盘。
 * <p>
 * 字段约束：
 * <ul>
 *   <li>agentType：仅 NORMAL。监督者 / 路由不再支持</li>
 * </ul>
 * <p>
 * <b>v4.0 资产化改造（Agent 配置优化）</b>：
 * <ul>
 *   <li><b>删除</b> {@code model} / {@code modelApiKey} / {@code modelBaseUrl} 三个手填字段；
 *       <b>新增</b> {@link #modelId}（模型管理业务编号 num 引用）。运行时按 modelId 经
 *       {@code ModelCredentialResolver} 解析模型管理记录取 modelId/baseUrl/apiKey 装配 LLM，
 *       Agent 不再自带模型凭证快照。</li>
 *   <li><b>新增</b> {@link #sandboxRef}（沙箱管理引用，单选可空）。</li>
 *   <li>原 {@code mcpNums} <b>重命名为</b> {@link #toolNums}（工具引用，含 MCP / FunctionCall，多选）。</li>
 * </ul>
 */
@Getter
@Setter
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ConfigSnapshot {

    /**
     * Agent 名称（v3.0 起纳入版本快照）。
     * <p>
     * 草稿编辑时由前端 step1.name 写入；发布事务内同步到 {@code agent.name} 主表字段，
     * 让列表 / 详情头展示与版本一致。
     */
    private String name;

    /** Agent 描述（v3.0 起纳入版本快照），同 {@link #name} 同步规则 */
    private String description;

    /** 行为类型。新建只接受 NORMAL，历史数据里可能仍有 SUPERVISOR / ROUTER */
    private AgentType agentType;

    /**
     * 执行引擎。空值视为 {@link AgentEngine#DEFAULT}。
     */
    private AgentEngine engine;

    /**
     * ACP 引擎画像。仅 {@link AgentEngine#ACP} 生效；空值视为 {@link AcpEngineProfile#FALLBACK}。
     * <p>
     * 新增引擎只需扩展 {@link AcpEngineProfile} 与能力目录，不改本值对象结构。
     */
    private AcpEngineProfile engineProfile;

    /** 系统提示词，作用于全部对话 */
    private String systemPrompt;
    /** 用户提示词模板，可含占位符 */
    private String userPrompt;
    /**
     * 关联模型的业务编号 num（v4.0：模型管理引用，替代原 model/modelApiKey/modelBaseUrl 手填）。
     * <p>
     * 存模型管理的 num（如 {@code MDL...}），全局唯一稳定；运行时按本字段经
     * {@code ModelCredentialResolver} 解析模型管理记录取 modelId / baseUrl / apiKey(解密) 装配 LLM。
     * 发布时校验对应模型为 ENABLED；运行时再校验兜底。
     */
    private String modelId;
    /** 采样温度 0.0~2.0 */
    private Double temperature;
    /**
     * 是否启用 Plan 模式；本期仅持久化和展示，运行时不消费
     */
    private Boolean enablePlan;

    /** 最大迭代轮次（ReAct 循环次数），默认 10 */
    private Integer maxIters;

    /**
     * 是否记录该用户的长期记忆。缺省 false：不写 MEMORY.md、不入库。
     */
    private Boolean enableLongTermMemory;

    /**
     * 是否启用内置表单填写（{@code request_user_input} external tool）。
     * <p>缺省 false：不注册该工具；为 true 时 Agent 可在执行中暂停向用户索取表单。
     * 与 {@link #enableStructuredOutput} 互斥。
     */
    private Boolean enableUserFormInput;

    /**
     * 是否要求最终回复符合 {@link #jsonSchema}。
     * <p>缺省 false。开启后流式 invoke 拒绝，调用方改走同步 JSON 接口。
     */
    private Boolean enableStructuredOutput;

    /**
     * 结构化输出的 JSON Schema。根类型必须是 object。仅 {@link #enableStructuredOutput} 为 true 时校验。
     */
    private Map<String, Object> jsonSchema;

    /**
     * 是否向模型请求深度思考。
     * <p>缺省以及 null 都按打开处理。显式 false 时按厂商协议关闭；厂商不接受该参数则本次调用失败。
     */
    private Boolean enableThinking;

    /** Harness 上下文压缩策略 */
    private CompactionPolicy compaction;
    /** OpenCode 上下文窗口与自动压缩配置；null 表示沿用 OpenCode 默认值 */
    private OpenCodeContextConfig openCodeContext;
    /** 挂载的 Skill 业务编号列表（多选） */
    private List<String> skillNums;
    /** 挂载的工具业务编号列表（v4.0：原 mcpNums 重命名；含 MCP / FunctionCall，多选） */
    private List<String> toolNums;
    /** 挂载的 Skill 版本引用列表；新写入优先使用 */
    private List<SkillRef> skillRefs;
    /** 挂载的工具版本引用列表；工具具备版本能力后按 versionNum 解析 */
    private List<ToolRef> toolRefs;
    /** 关联沙箱的引用标识（v4.0 新增：沙箱管理引用，单选可空） */
    private String sandboxRef;

    /**
     * 是否将 Invoke 入站请求头按 {@link #headerEnvMappings} 注入沙箱环境变量。
     * <p>缺省 false；仅绑定沙箱时有意义。
     */
    private Boolean headerEnvInjectEnabled;

    /**
     * 请求头 → 沙箱环境变量映射表；仅 {@link #headerEnvInjectEnabled}=true 时消费。
     */
    private List<HeaderEnvMapping> headerEnvMappings;

    /** 记忆配置（v2.5 重构：策略枚举 + 短期窗口 N） */
    private MemoryConfig memoryConfig;

    /** 每秒最大调用次数 */
    private Integer qps;
    /** 每日预算（次数 / token，按运营协议口径） */
    private Integer dailyBudget;

    /**
     * @return 配置中的引擎；未填写时为默认引擎
     */
    public AgentEngine engineOrDefault() {
        return engine == null ? AgentEngine.DEFAULT : engine.canonical();
    }

    /**
     * @return 配置中的引擎画像；默认引擎返回 {@code null}，ACP 未填写时返回兜底画像
     */
    public AcpEngineProfile profileOrDefault() {
        if (engineOrDefault() == AgentEngine.DEFAULT) {
            return null;
        }
        return engineProfile == null ? AcpEngineProfile.FALLBACK : engineProfile;
    }

    /**
     * 历史数据归一：engine 为空视为默认引擎；ACP 下 profile 为空则取兜底画像。
     * <p>
     * 只做内存归一，不触碰持久化；双写由调用方在保存时完成。
     */
    public void normalizeEngine() {
        if (engine == null) {
            engine = AgentEngine.DEFAULT;
        } else {
            // 历史值 OPENCODE 在此一次性改写为 ACP，此后不再出现
            engine = engine.canonical();
        }
        if (engine == AgentEngine.DEFAULT) {
            engineProfile = null;
            return;
        }
        if (engineProfile == null) {
            engineProfile = AcpEngineProfile.FALLBACK;
        }
    }

    /**
     * 按能力矩阵校验配置组合。
     * <p>
     * 默认引擎沿用原有校验（不做额外限制）。ACP 引擎按画像档位判断：
     * <ul>
     *   <li>结构化输出仅 NATIVE / VALIDATED 可开启；</li>
     *   <li>表单追问仅 FORM 可开启；</li>
     *   <li>两者不能同时开启（沿用现有互斥：同步 JSON 接口与流式暂停语义冲突）。</li>
     * </ul>
     */
    public void ensureEngineCompatible() {
        if (engineOrDefault() == AgentEngine.DEFAULT) {
            return;
        }
        EngineCapability capability = EngineCapabilityCatalog.of(engineOrDefault(), profileOrDefault());
        if (Boolean.TRUE.equals(enableStructuredOutput) && !capability.structuredOutputSupported()) {
            throw new IllegalArgumentException(
                    "引擎 " + profileOrDefault() + " 不支持结构化输出");
        }
        if (Boolean.TRUE.equals(enableUserFormInput) && !capability.userFormSupported()) {
            throw new IllegalArgumentException(
                    "引擎 " + profileOrDefault() + " 不支持表单填写");
        }
        if (Boolean.TRUE.equals(enableStructuredOutput) && Boolean.TRUE.equals(enableUserFormInput)) {
            throw new IllegalArgumentException("ACP 引擎不能同时开启结构化输出和表单追问");
        }
    }
}
