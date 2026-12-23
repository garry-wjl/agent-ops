package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxKeepAliveService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ACP 预热：会话创建后提前把桥和引擎进程拉起来，缩短首问首帧。
 * <p>
 * 只做「配置面落盘 + 起桥 + initialize + session/new」，不打 dummy prompt，避免预热产生模型计费。
 * 技能文件必须在起引擎前落盘：引擎只在进程启动时扫描技能目录并缓存。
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
    private final SessionSandboxKeepAliveService sandboxKeepAlive;
    private final AgentEngineProperties agentEngineProperties;
    private final SandboxProperties sandboxProperties;
    private final List<EngineConfigRenderer> renderers;
    private final ModelCredentialResolver modelCredentialResolver;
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
        // 预热与首问必须写出完全一致的引擎启动环境，否则首问会触发桥重启引擎。
        // 沙箱静态 env 只进创建容器参数，不进 .agentops-engine.json。
        String baseRoot = sandboxProperties.resolveWorkspaceRoot();
        String root = AcpAgentEngine.sessionWorkspaceRoot(baseRoot, profile, sessionNum);
        Map<String, String> engineEnv = AcpAgentEngine.engineStartEnv(sessionNum,
                AcpAgentEngine.sessionDataDir(baseRoot, profile, sessionNum));
        Map<String, String> env = sandboxProvisioner.mergeWithSandboxEnv(snapshot, engineEnv);
        reactor.core.Disposable keepAlive = null;
        try {
            long started = System.currentTimeMillis();
            String instanceId = sandboxProvisioner.ensure(AcpAgentEngine.SANDBOX_KEY_PREFIX, sessionNum,
                    snapshot, env, template, null);
            keepAlive = sandboxKeepAlive.start(AcpAgentEngine.SANDBOX_KEY_PREFIX + sessionNum, instanceId);
            Map<String, String> files = new LinkedHashMap<>();
            files.put(AcpWorkspaceLayout.BRIDGE_SCRIPT, scriptRepository.bridgeScript());
            files.put(AcpWorkspaceLayout.TURN_SCRIPT, scriptRepository.turnScript());
            files.put(AcpWorkspaceLayout.ENGINE_FILE, engineConfig(profileConfig, snapshot, engineEnv));
            // 技能必须在起引擎前落盘：OpenCode 在进程启动时扫描技能目录并永久缓存，
            // 预热先起进程、首问才写技能，会让整个会话看不到任何 Skill 及其附件。
            files.putAll(skillFiles(profile, snapshot, workspaceNum, sessionNum));
            files.put(AcpWorkspaceLayout.SKILLS_STAMP_FILE,
                    AcpAgentEngine.skillStamp(files, rendererOf(profile).skillPrefixes()));
            // 不写 prompt 文件：预热与首问并发时会把首问的 prompt 覆盖成空
            // 不写 MCP 文件：桥缺失时按空列表建会话，首问落盘真实工具后由桥按指纹重建；
            // 预热写 "[]" 会覆盖首问已写入的 FunctionCall MCP，导致工具永久不可见。
            bridgeClient.pushWorkspace(instanceId, sessionNum, env, root, files);
            bridgeClient.ensureBridge(instanceId, sessionNum,
                    sandboxProperties.withLoongsuiteEnv(env), root);
            log.info("[acp] 预热完成 sessionNum={} profile={} costMs={}",
                    sessionNum, profile, System.currentTimeMillis() - started);
        } catch (Exception ex) {
            log.warn("[acp] 预热失败 sessionNum={}: {}", sessionNum, ex.getMessage());
        } finally {
            if (keepAlive != null) {
                keepAlive.dispose();
            }
        }
    }

    /**
     * 预热落盘的 Skill 文件树：与首问共用同一份渲染逻辑，只取技能目录下的文件。
     * <p>
     * 只在引擎侧重：技能文件缺失时引擎启动就扫不到，之后重建会话也不会重扫。
     *
     * @param profile      引擎画像
     * @param snapshot     配置快照
     * @param workspaceNum 工作空间编号
     * @param sessionNum   会话编号
     * @return 相对工作区根的文件表；无技能或渲染失败时为空表
     */
    private Map<String, String> skillFiles(AcpEngineProfile profile, AgentDTO.ConfigSnapshot snapshot,
                                           String workspaceNum, String sessionNum) {
        try {
            EngineConfigRenderer renderer = rendererOf(profile);
            List<String> prefixes = renderer.skillPrefixes();
            if (prefixes == null || prefixes.isEmpty()) {
                return Map.of();
            }
            String modelNum = snapshot.getModelId();
            if (modelNum == null || modelNum.isBlank()) {
                return Map.of();
            }
            Map<String, String> rendered = renderer.render(new EngineConfigContext(
                    workspaceNum, sessionNum, snapshot, modelCredentialResolver.resolve(modelNum), "", null));
            Map<String, String> skills = new LinkedHashMap<>();
            rendered.forEach((path, content) -> {
                for (String prefix : prefixes) {
                    if (path.startsWith(prefix)) {
                        skills.put(path, content);
                        return;
                    }
                }
            });
            return skills;
        } catch (Exception ex) {
            // 预热失败不阻断首问：首问仍会完整落盘，桥据指纹重启引擎兜底
            log.warn("[acp] 预热技能落盘失败 sessionNum={}: {}", sessionNum, ex.getMessage());
            return Map.of();
        }
    }

    /** 按画像取配置渲染器。 */
    private EngineConfigRenderer rendererOf(AcpEngineProfile profile) {
        return renderers.stream()
                .filter(renderer -> renderer.profile() == profile)
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("引擎画像 " + profile + " 缺少配置渲染器"));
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
