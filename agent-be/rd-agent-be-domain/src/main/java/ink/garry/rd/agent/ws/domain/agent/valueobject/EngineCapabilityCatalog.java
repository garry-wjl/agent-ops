package ink.garry.rd.agent.ws.domain.agent.valueobject;

import java.util.EnumMap;
import java.util.Map;

/**
 * 引擎能力目录：按引擎与画像给出能力档位。
 * <p>
 * 放在领域层而不是配置里，原因是保存/发布校验发生在领域对象内部，不能反向依赖应用层或配置中心。
 * 后续需要按模型维度细分时，由应用层的 {@link EngineCapabilityResolver} 实现覆盖，
 * 本类的输出作为兜底基准。
 * <p>
 * 未验证的引擎一律给最保守档位，宁可禁用也不要出现"配置页允许、运行必失败"。
 */
public final class EngineCapabilityCatalog {

    private static final Map<AcpEngineProfile, EngineCapability> ACP_CAPABILITIES =
            new EnumMap<>(AcpEngineProfile.class);

    /** 进程内 Harness 的档位 */
    private static final EngineCapability HARNESS = EngineCapability.builder()
            .structuredOutput(EngineCapability.StructuredLevel.NATIVE)
            .userFormInput(EngineCapability.FormLevel.FORM)
            .thinkingToggle(EngineCapability.ThinkingLevel.CONFIG_OPTION)
            .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
            .compaction(EngineCapability.CompactionLevel.CONFIGURABLE)
            .modelSelect(EngineCapability.ModelLevel.PLATFORM_INJECTED)
            .mcpServers(EngineCapability.McpLevel.STDIO_HTTP)
            .sessionResume(EngineCapability.ResumeLevel.NONE)
            .imageInput(EngineCapability.ImageLevel.SUPPORTED)
            .usageReport(EngineCapability.UsageLevel.FULL)
            .build();

    static {
        ACP_CAPABILITIES.put(AcpEngineProfile.OPENCODE, EngineCapability.builder()
                .structuredOutput(EngineCapability.StructuredLevel.NATIVE)
                .userFormInput(EngineCapability.FormLevel.FORM)
                .thinkingToggle(EngineCapability.ThinkingLevel.CONFIG_OPTION)
                .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
                .compaction(EngineCapability.CompactionLevel.CONFIGURABLE)
                .modelSelect(EngineCapability.ModelLevel.PLATFORM_INJECTED)
                .mcpServers(EngineCapability.McpLevel.STDIO_HTTP)
                .sessionResume(EngineCapability.ResumeLevel.LOAD_AND_RESUME)
                .imageInput(EngineCapability.ImageLevel.SUPPORTED)
                .usageReport(EngineCapability.UsageLevel.FULL)
                .build());

        // 以下三个画像尚未完成能力验证，按最保守档位登记
        ACP_CAPABILITIES.put(AcpEngineProfile.CODEBUDDY, EngineCapability.builder()
                .structuredOutput(EngineCapability.StructuredLevel.PROMPT_ONLY)
                .userFormInput(EngineCapability.FormLevel.PERMISSION_ONLY)
                .thinkingToggle(EngineCapability.ThinkingLevel.NONE)
                .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
                .compaction(EngineCapability.CompactionLevel.EVENT_ONLY)
                .modelSelect(EngineCapability.ModelLevel.REGISTERED_ONLY)
                .mcpServers(EngineCapability.McpLevel.NONE)
                .sessionResume(EngineCapability.ResumeLevel.NONE)
                .imageInput(EngineCapability.ImageLevel.NONE)
                .usageReport(EngineCapability.UsageLevel.PARTIAL)
                .build());

        ACP_CAPABILITIES.put(AcpEngineProfile.QWEN_CODE, EngineCapability.builder()
                .structuredOutput(EngineCapability.StructuredLevel.PROMPT_ONLY)
                .userFormInput(EngineCapability.FormLevel.PERMISSION_ONLY)
                .thinkingToggle(EngineCapability.ThinkingLevel.NONE)
                .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
                .compaction(EngineCapability.CompactionLevel.EVENT_ONLY)
                .modelSelect(EngineCapability.ModelLevel.REGISTERED_ONLY)
                .mcpServers(EngineCapability.McpLevel.NONE)
                .sessionResume(EngineCapability.ResumeLevel.NONE)
                .imageInput(EngineCapability.ImageLevel.NONE)
                .usageReport(EngineCapability.UsageLevel.PARTIAL)
                .build());

        ACP_CAPABILITIES.put(AcpEngineProfile.CLAUDE_CODE, EngineCapability.builder()
                .structuredOutput(EngineCapability.StructuredLevel.PROMPT_ONLY)
                .userFormInput(EngineCapability.FormLevel.PERMISSION_ONLY)
                .thinkingToggle(EngineCapability.ThinkingLevel.NONE)
                .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
                .compaction(EngineCapability.CompactionLevel.EVENT_ONLY)
                .modelSelect(EngineCapability.ModelLevel.PLATFORM_INJECTED)
                .mcpServers(EngineCapability.McpLevel.NONE)
                .sessionResume(EngineCapability.ResumeLevel.NONE)
                .imageInput(EngineCapability.ImageLevel.NONE)
                .usageReport(EngineCapability.UsageLevel.PARTIAL)
                .build());
    }

    private EngineCapabilityCatalog() {
    }

    /**
     * 按引擎与画像取能力档位。
     *
     * @param engine  引擎类型，可空（视为默认引擎）
     * @param profile 引擎画像，默认引擎可空
     * @return 能力档位；未知画像返回最保守档位
     */
    public static EngineCapability of(AgentEngine engine, AcpEngineProfile profile) {
        if (engine == null || engine == AgentEngine.DEFAULT) {
            return HARNESS;
        }
        AcpEngineProfile effective = profile == null ? AcpEngineProfile.FALLBACK : profile;
        return ACP_CAPABILITIES.getOrDefault(effective, CONSERVATIVE);
    }

    /** 完全未知引擎的兜底档位 */
    private static final EngineCapability CONSERVATIVE = EngineCapability.builder()
            .structuredOutput(EngineCapability.StructuredLevel.NONE)
            .userFormInput(EngineCapability.FormLevel.NONE)
            .thinkingToggle(EngineCapability.ThinkingLevel.NONE)
            .longTermMemory(EngineCapability.MemoryLevel.PLATFORM)
            .compaction(EngineCapability.CompactionLevel.NONE)
            .modelSelect(EngineCapability.ModelLevel.REGISTERED_ONLY)
            .mcpServers(EngineCapability.McpLevel.NONE)
            .sessionResume(EngineCapability.ResumeLevel.NONE)
            .imageInput(EngineCapability.ImageLevel.NONE)
            .usageReport(EngineCapability.UsageLevel.NONE)
            .build();
}
