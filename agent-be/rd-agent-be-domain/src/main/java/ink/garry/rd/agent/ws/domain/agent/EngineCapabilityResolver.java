package ink.garry.rd.agent.ws.domain.agent;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.agent.valueobject.EngineCapability;

/**
 * 引擎能力解析（领域策略接口）。
 * <p>
 * 领域层只定义契约，实现放在应用层，便于后续引入按模型维度的细分能力。
 * 当前实现直接委托 {@code EngineCapabilityCatalog}。
 */
public interface EngineCapabilityResolver {

    /**
     * 解析某个引擎在指定模型下的能力档位。
     *
     * @param engine  引擎类型，可空（视为默认引擎）
     * @param profile 引擎画像，默认引擎可空
     * @param modelId 模型业务编号；当前实现可忽略，为后续按模型细分预留
     * @return 能力档位
     */
    EngineCapability capabilityOf(AgentEngine engine, AcpEngineProfile profile, String modelId);
}
