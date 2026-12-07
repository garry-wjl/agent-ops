package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.agent.valueobject.EngineCapability;
import ink.garry.rd.agent.ws.domain.agent.valueobject.EngineCapabilityCatalog;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 通道选择：按画像的通道声明表与本轮启用的能力求通道。
 * <p>
 * 硬约束：本类不得出现任何引擎画像名称字面量。新增引擎只允许改配置，
 * 否则通道选择会退化成 if-else 链，扩展性目标失效。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EngineRunChannelResolver {

    /** 能力词表：结构化输出（平台统一词表，不是引擎名） */
    public static final String CAP_STRUCTURED_OUTPUT = "structuredOutput";

    private final AcpRunProperties properties;

    /**
     * 求本轮通道。
     *
     * @param engine             引擎类型
     * @param profile            引擎画像
     * @param activeCapabilities 本轮启用的能力词表
     * @return 通道；非 ACP 引擎或 ACP 关闭时一律返回私有 HTTP 通道
     */
    public EngineRunChannel resolve(AgentEngine engine, AcpEngineProfile profile,
                                    Collection<String> activeCapabilities) {
        if (engine == null || engine != AgentEngine.ACP) {
            return EngineRunChannel.NATIVE_HTTP;
        }
        if (!properties.isEnabled()) {
            return EngineRunChannel.NATIVE_HTTP;
        }
        AcpRunProperties.Profile profileConfig = properties.profileOf(profile);
        EngineCapability capability = EngineCapabilityCatalog.of(AgentEngine.ACP, profile);
        if (requiresNativeTransport(profileConfig, capability, activeCapabilities)) {
            log.debug("[acp] 通道 NATIVE_HTTP profile={} 命中私有通道声明", profile);
            return EngineRunChannel.NATIVE_HTTP;
        }
        return properties.getDefaultTransport();
    }

    /**
     * 组装本轮启用的能力词表。
     *
     * @param structuredOutputEnabled 是否开启结构化输出
     * @return 能力词表
     */
    public static Set<String> activeCapabilities(boolean structuredOutputEnabled) {
        Set<String> capabilities = new LinkedHashSet<>();
        if (structuredOutputEnabled) {
            capabilities.add(CAP_STRUCTURED_OUTPUT);
        }
        return capabilities;
    }

    /**
     * 判断本轮是否有能力要求走引擎私有通道。
     */
    private boolean requiresNativeTransport(AcpRunProperties.Profile profileConfig,
                                            EngineCapability capability,
                                            Collection<String> activeCapabilities) {
        for (String capabilityName : profileConfig.getTransports().keySet()) {
            if (EngineRunChannel.NATIVE_HTTP != profileConfig.transportOf(capabilityName)) {
                continue;
            }
            if (isNativeCapabilityActive(capabilityName, capability, activeCapabilities)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断某能力在本轮生效且达到原生档位。
     * <p>
     * 新增需要私有通道的能力时在此补分支；词表属于平台能力，不是引擎名。
     */
    private boolean isNativeCapabilityActive(String capabilityName, EngineCapability capability,
                                             Collection<String> activeCapabilities) {
        if (!activeCapabilities.contains(capabilityName)) {
            return false;
        }
        if (CAP_STRUCTURED_OUTPUT.equals(capabilityName)) {
            return capability.getStructuredOutput() == EngineCapability.StructuredLevel.NATIVE;
        }
        log.warn("[acp] 未识别的通道声明能力 {}，按不走私有通道处理", capabilityName);
        return false;
    }
}
