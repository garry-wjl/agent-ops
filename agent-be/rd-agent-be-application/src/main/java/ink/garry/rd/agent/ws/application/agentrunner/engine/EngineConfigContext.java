package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.JsonNode;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;

/**
 * 配置面渲染入参。
 *
 * @param workspaceNum 工作空间编号
 * @param sessionNum   会话编号
 * @param snapshot     配置快照
 * @param credential   已解析的模型凭证
 * @param prompt       本轮渲染后的完整提示词
 * @param schema       本轮结构化输出 Schema，可空
 */
public record EngineConfigContext(String workspaceNum, String sessionNum,
                                  AgentDTO.ConfigSnapshot snapshot, ModelCredential credential,
                                  String prompt, JsonNode schema) {
}
