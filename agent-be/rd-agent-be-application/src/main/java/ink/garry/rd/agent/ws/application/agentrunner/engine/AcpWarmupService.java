package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ACP 预热：会话创建后提前把桥和引擎进程拉起来，缩短首问首帧。
 * <p>
 * 只做「起桥 + initialize + session/new」，不打 dummy prompt，避免预热产生模型计费。
 * 预热失败不阻断首问，只记日志。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AcpWarmupService {

    private final AcpRunProperties properties;
    private final AcpBridgeClient bridgeClient;
    private final AcpScriptRepository scriptRepository;
    private final SessionSandboxProvisioner sandboxProvisioner;
    private final AgentEngineProperties agentEngineProperties;
    private final SandboxProperties sandboxProperties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 异步预热 ACP 桥。
     *
     * @param agent        已装配的 Agent
     * @param sessionNum   会话编号
     * @param operatorId   操作人
     * @param workspaceNum 工作空间
     */
    @Async("agentInvokeExecutor")
    public void warmup(AgentDTO agent, String sessionNum, String operatorId, String workspaceNum) {
        if (!properties.isEnabled() || agent == null || agent.getConfigSnapshot() == null) {
            return;
        }
        AgentDTO.ConfigSnapshot snapshot = agent.getConfigSnapshot();
        AcpEngineProfile profile = AcpEngineProfile.fromNullable(snapshot.getEngineProfile(), AgentEngine.ACP);
        AcpRunProperties.Profile profileConfig = properties.profileOf(profile);
        String template = profileConfig.getTemplate() == null || profileConfig.getTemplate().isBlank()
                ? sandboxProperties.getOpencodeTemplate() : profileConfig.getTemplate();
        // 预热与首问必须写出完全一致的引擎启动环境，否则首问会触发桥重启引擎
        Map<String, String> engineEnv = AcpAgentEngine.engineStartEnv(sessionNum);
        Map<String, String> env = new LinkedHashMap<>(engineEnv);
        String root = sandboxProperties.resolveWorkspaceRoot();
        try {
            long started = System.currentTimeMillis();
            String instanceId = sandboxProvisioner.ensure(AcpAgentEngine.SANDBOX_KEY_PREFIX, sessionNum,
                    snapshot, env, template, null);
            Map<String, String> files = new HashMap<>();
            files.put(AcpWorkspaceLayout.BRIDGE_SCRIPT, scriptRepository.bridgeScript());
            files.put(AcpWorkspaceLayout.TURN_SCRIPT, scriptRepository.turnScript());
            files.put(AcpWorkspaceLayout.ENGINE_FILE, engineConfig(profileConfig, snapshot, engineEnv));
            // 不写 prompt 文件：预热与首问并发时会把首问的 prompt 覆盖成空
            // 不写 MCP 文件：桥缺失时按空列表建会话，首问落盘真实工具后由桥按指纹重建；
            // 预热写 "[]" 会覆盖首问已写入的 FunctionCall MCP，导致工具永久不可见。
            bridgeClient.pushWorkspace(instanceId, sessionNum, env, root, files);
            bridgeClient.ensureBridge(instanceId, sessionNum, env, root);
            log.info("[acp] 预热完成 sessionNum={} profile={} costMs={}",
                    sessionNum, profile, System.currentTimeMillis() - started);
        } catch (Exception ex) {
            log.warn("[acp] 预热失败 sessionNum={}: {}", sessionNum, ex.getMessage());
        }
    }

    private String engineConfig(AcpRunProperties.Profile profileConfig, AgentDTO.ConfigSnapshot snapshot,
                                Map<String, String> env) throws Exception {
        Map<String, Object> config = new HashMap<>();
        config.put("command", profileConfig.getCommand());
        config.put("args", profileConfig.getArgs());
        Map<String, String> merged = new HashMap<>(profileConfig.getEnv());
        merged.putAll(env);
        AcpAgentEngine.appendBridgeRuntimeEnv(merged, agentEngineProperties);
        config.put("env", merged);
        config.put("idleTimeoutSeconds", properties.getBridgeIdleTimeout().toSeconds());
        config.put("startupTimeoutSeconds", properties.getBridgeStartTimeout().toSeconds());
        config.put("heartbeatIntervalSeconds", properties.getTurnHeartbeatInterval().toSeconds());
        config.put("userFormInput", Boolean.TRUE.equals(snapshot.getEnableUserFormInput()));
        return objectMapper.writeValueAsString(config);
    }
}
