package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.agent.StructuredOutputRules;
import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.common.util.HttpHeaderUtil;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ACP 通道：在沙箱内通过 ACP 桥跑一轮，并把帧翻译成平台既有事件。
 * <p>
 * 三平面职责边界：
 * <ul>
 *   <li>配置面：{@link EngineConfigRenderer} 按引擎格式写文件；</li>
 *   <li>运行面：本类只管会话生命周期、桥驱动与帧下发；</li>
 *   <li>控制面：鉴权、限流、审计、历史与记账都在上层，不在此类。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AcpAgentEngine {

    /** ACP 通道的沙箱绑定键前缀；不做键迁移，与 HTTP 通道互不读取 */
    static final String SANDBOX_KEY_PREFIX = "acp:sandbox:";

    private final SessionSandboxProvisioner sandboxProvisioner;
    private final ModelCredentialResolver modelCredentialResolver;
    private final List<EngineConfigRenderer> renderers;
    private final AcpBridgeClient bridgeClient;
    private final AcpScriptRepository scriptRepository;
    private final AcpRunProperties properties;
    private final SandboxProperties sandboxProperties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 跑一轮。
     *
     * @param agent       已按版本装好的 Agent
     * @param content     本轮输入
     * @param sessionNum  会话编号
     * @param operatorId  操作人
     * @param workspaceNum 工作空间
     * @param runId       运行编号，可空
     * @param schema      结构化输出 Schema，可空
     * @param sink        同步结构化结果，可空（ACP 通道暂不产出原生结构化结果）
     * @return 既有帧
     */
    public Flux<AgentInvokeFrame> run(AgentDTO agent, NormalizedInvokeContent content, String sessionNum,
                                      String operatorId, String workspaceNum, String runId,
                                      JsonNode schema, AtomicReference<StructuredInvokeVO> sink) {
        AgentDTO.ConfigSnapshot snapshot = agent == null ? null : agent.getConfigSnapshot();
        Map<String, String> inbound = HttpHeaderUtil.getHeaderMap();
        return Flux.create(emitter -> {
            try {
                if (snapshot == null || snapshot.getModelId() == null || snapshot.getModelId().isBlank()) {
                    throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "ACP 引擎需要选择已启用的模型");
                }
                ModelCredential credential = modelCredentialResolver.resolve(snapshot.getModelId());
                AcpEngineProfile profile = AcpEngineProfile.fromNullable(snapshot.getEngineProfile(), AgentEngine.ACP);
                AcpRunProperties.Profile profileConfig = properties.profileOf(profile);
                EngineConfigRenderer renderer = rendererOf(profile);

                log.info("[acp] turn start sessionNum={} profile={} model={}",
                        sessionNum, profile, credential.modelId());
                Map<String, String> env = new LinkedHashMap<>(
                        HeaderEnvInjector.resolve(snapshot, inbound));
                env.put("PYTHONUNBUFFERED", "1");
                env.put("AGENTOPS_SESSION_NUM", sessionNum);

                String template = profileConfig.getTemplate() == null || profileConfig.getTemplate().isBlank()
                        ? sandboxProperties.getOpencodeTemplate() : profileConfig.getTemplate();
                String instanceId = sandboxProvisioner.ensure(SANDBOX_KEY_PREFIX, sessionNum, snapshot,
                        env, template, null);
                String root = sandboxProperties.resolveWorkspaceRoot();

                String prompt = OpenCodeAgentEngine.buildPrompt(snapshot, content,
                        StructuredOutputRules.thinkingOn(snapshot.getEnableThinking()));

                Map<String, String> files = new LinkedHashMap<>(renderer.render(
                        new EngineConfigContext(workspaceNum, sessionNum, snapshot, credential, prompt, schema)));
                files.put(AcpWorkspaceLayout.BRIDGE_SCRIPT, scriptRepository.bridgeScript());
                files.put(AcpWorkspaceLayout.TURN_SCRIPT, scriptRepository.turnScript());
                files.put(AcpWorkspaceLayout.ENGINE_FILE, engineConfig(profileConfig, env));
                files.put(AcpWorkspaceLayout.ENV_TURN_FILE, turnEnv(runId, credential));

                bridgeClient.pushWorkspace(instanceId, sessionNum, env, root, files);
                bridgeClient.ensureBridge(instanceId, sessionNum, env, root);

                AcpFrameTranslator translator = new AcpFrameTranslator(snapshot.getName());
                bridgeClient.runTurn(instanceId, sessionNum, env, root,
                        properties.getTurnTimeout().toSeconds(), line -> {
                            for (AgentInvokeFrame frame : translator.onLine(line)) {
                                emitter.next(frame);
                            }
                        });
                for (AgentInvokeFrame frame : translator.onEnd()) {
                    emitter.next(frame);
                }
                if (sink != null) {
                    log.warn("[acp] 结构化输出未在 ACP 通道产出，sessionNum={}", sessionNum);
                }
                emitter.complete();
            } catch (BusinessException ex) {
                emitter.error(ex);
            } catch (Exception ex) {
                emitter.error(new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "ACP 执行失败: " + ex.getMessage()));
            }
        });
    }

    /**
     * 按画像取配置渲染器。新增引擎时只需新增一个实现 Bean，无需改本类。
     */
    private EngineConfigRenderer rendererOf(AcpEngineProfile profile) {
        return renderers.stream()
                .filter(renderer -> renderer.profile() == profile)
                .findFirst()
                .orElseThrow(() -> new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "引擎画像 " + profile + " 缺少配置渲染器"));
    }

    /** 引擎启动描述：命令、参数与启动环境。 */
    private String engineConfig(AcpRunProperties.Profile profileConfig, Map<String, String> env) {
        try {
            Map<String, Object> config = new HashMap<>();
            config.put("command", profileConfig.getCommand());
            config.put("args", profileConfig.getArgs());
            Map<String, String> merged = new HashMap<>(profileConfig.getEnv());
            merged.putAll(env);
            config.put("env", merged);
            return objectMapper.writeValueAsString(config);
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "引擎启动描述生成失败: " + ex.getMessage());
        }
    }

    /** 每轮变化的环境变量，写文件后由工具桥与引擎子进程读取。 */
    private String turnEnv(String runId, ModelCredential credential) {
        try {
            Map<String, Object> env = new HashMap<>();
            env.put("AGENTOPS_RUN_ID", runId == null ? "" : runId);
            env.put("OC_MODEL_ID", credential.modelId());
            return objectMapper.writeValueAsString(env);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
