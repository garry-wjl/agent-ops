package ink.garry.rd.agent.ws.domain.agent.valueobject;

import lombok.Builder;
import lombok.Getter;

/**
 * 引擎能力矩阵：描述某个引擎画像在各平台能力上的档位。
 * <p>
 * 能力集合是平台的固定集合，档位随引擎不同；档位会驱动三件事：
 * 保存/发布时的组合校验、运行期的通道选择、前端的开关禁用与提示。
 * <p>
 * 本对象不持久化，由 {@link EngineCapabilityCatalog} 按引擎与画像推导。
 */
@Getter
@Builder
public class EngineCapability {

    /** 结构化输出档位 */
    private final StructuredLevel structuredOutput;
    /** 表单追问档位 */
    private final FormLevel userFormInput;
    /** 深度思考开关档位 */
    private final ThinkingLevel thinkingToggle;
    /** 长期记忆归属 */
    private final MemoryLevel longTermMemory;
    /** 上下文压缩档位 */
    private final CompactionLevel compaction;
    /** 模型选择方式 */
    private final ModelLevel modelSelect;
    /** MCP 工具注入方式 */
    private final McpLevel mcpServers;
    /** 会话续接方式 */
    private final ResumeLevel sessionResume;
    /** 图片/附件输入 */
    private final ImageLevel imageInput;
    /** 用量上报完整度 */
    private final UsageLevel usageReport;

    /** 是否允许开启结构化输出：只有原生约束与平台校验重试两档可用 */
    public boolean structuredOutputSupported() {
        return structuredOutput == StructuredLevel.NATIVE || structuredOutput == StructuredLevel.VALIDATED;
    }

    /** 是否支持多字段表单追问 */
    public boolean userFormSupported() {
        return userFormInput == FormLevel.FORM;
    }

    /** 结构化输出档位 */
    public enum StructuredLevel {
        /** 引擎原生约束解码 */
        NATIVE,
        /** 平台侧 prompt 约束 + 校验重试 */
        VALIDATED,
        /** 仅 prompt 约束，无重试，不允许开启 */
        PROMPT_ONLY,
        /** 不支持 */
        NONE
    }

    /** 表单追问档位 */
    public enum FormLevel {
        /** 支持多字段表单 */
        FORM,
        /** 仅支持允许/拒绝 */
        PERMISSION_ONLY,
        /** 不支持 */
        NONE
    }

    /** 深度思考开关档位 */
    public enum ThinkingLevel {
        /** 通过引擎配置项控制 */
        CONFIG_OPTION,
        /** 通过 prompt 约束 */
        PROMPT,
        /** 不支持 */
        NONE
    }

    /** 长期记忆归属 */
    public enum MemoryLevel {
        /** 平台负责写入会话目录 */
        PLATFORM,
        /** 引擎自有实现 */
        ENGINE,
        /** 不支持 */
        NONE
    }

    /** 上下文压缩档位 */
    public enum CompactionLevel {
        /** 可配置策略 */
        CONFIGURABLE,
        /** 仅上报事件，不可配置 */
        EVENT_ONLY,
        /** 不支持 */
        NONE
    }

    /** 模型选择方式 */
    public enum ModelLevel {
        /** 平台可注入任意模型凭证 */
        PLATFORM_INJECTED,
        /** 只能用引擎自身注册的模型目录 */
        REGISTERED_ONLY
    }

    /** MCP 工具注入方式 */
    public enum McpLevel {
        /** 支持 stdio 与 HTTP */
        STDIO_HTTP,
        /** 仅支持 HTTP */
        HTTP_ONLY,
        /** 不支持 */
        NONE
    }

    /** 会话续接方式 */
    public enum ResumeLevel {
        /** 支持重放历史的加载 */
        LOAD,
        /** 仅支持恢复，不重放 */
        RESUME,
        /** 同时支持恢复与加载 */
        LOAD_AND_RESUME,
        /** 不支持 */
        NONE
    }

    /** 图片/附件输入 */
    public enum ImageLevel {
        /** 支持 */
        SUPPORTED,
        /** 不支持 */
        NONE
    }

    /** 用量上报完整度 */
    public enum UsageLevel {
        /** 输入输出与成本齐全 */
        FULL,
        /** 只有部分用量 */
        PARTIAL,
        /** 无用量 */
        NONE
    }
}
