package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.application.agent.StructuredOutputRules;
import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.RequestUserInputTool;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxKeepAliveService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRequiredEvent;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.tool.dto.ToolDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.common.util.HttpHeaderUtil;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import io.agentscope.core.message.ToolUseBlock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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

    private static final String MCP_FILE = ".agentops-mcp.json";
    private static final String IMAGES_FILE = ".agentops-images.json";
    private static final String ATTACHMENTS_FILE = ".agentops-attachments.json";
    /** 上下文重建时回灌的历史轮数上限 */
    private static final int HISTORY_LIMIT = 10;
    /** 单张图片字节上限（4MB），超限不进 prompt，避免上下文爆炸 */
    private static final int IMAGE_MAX_BYTES = 4 * 1024 * 1024;

    private final SessionSandboxProvisioner sandboxProvisioner;
    private final SessionSandboxKeepAliveService sandboxKeepAlive;
    private final OpenCodeToolBridgeService toolBridgeService;
    private final ModelCredentialResolver modelCredentialResolver;
    private final List<EngineConfigRenderer> renderers;
    private final AcpBridgeClient bridgeClient;
    private final AcpScriptRepository scriptRepository;
    private final AcpRunProperties properties;
    private final AgentEngineProperties agentEngineProperties;
    private final SandboxProperties sandboxProperties;
    private final ToolQueryService toolQueryService;
    private final ToolRunnerFactory toolRunnerFactory;
    private final UserInputHitlService userInputHitlService;
    private final ink.garry.rd.agent.ws.domain.session.gateway.SessionReadGateway sessionReadGateway;
    private final ink.garry.rd.agent.ws.domain.attachment.gateway.OssObjectGateway ossObjectGateway;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * 跑一轮。
     *
     * @param agent        已按版本装好的 Agent
     * @param content      本轮输入
     * @param sessionNum   会话编号
     * @param operatorId   操作人
     * @param workspaceNum 工作空间
     * @param runId        运行编号，可空
     * @param schema       结构化输出 Schema，可空
     * @param sink         同步结构化结果，可空（ACP 通道暂不产出原生结构化结果）
     * @param promptVars   系统提示词变量，可空；平台侧先替换再下发
     * @return 既有帧
     */
    public Flux<AgentInvokeFrame> run(AgentDTO agent, NormalizedInvokeContent content, String sessionNum,
                                      String operatorId, String workspaceNum, String runId,
                                      JsonNode schema, AtomicReference<StructuredInvokeVO> sink,
                                      Map<String, String> promptVars) {
        AgentDTO.ConfigSnapshot snapshot = agent == null ? null : agent.getConfigSnapshot();
        Map<String, String> inbound = HttpHeaderUtil.getHeaderMap();
        // 请求线程写 Redis：工具桥 FC 回调读 inbound-headers；空 map 也写，避免沿用上轮脏头
        toolBridgeService.storeInboundHeaders(sessionNum, inbound);
        AcpEngineProfile profile = snapshot == null ? AcpEngineProfile.FALLBACK
                : AcpEngineProfile.fromNullable(snapshot.getEngineProfile(), AgentEngine.ACP);
        String sessionDir = sessionDir(sandboxProperties.resolveWorkspaceRoot(), profile, sessionNum);
        String root = sessionDir + "/workspace";
        String dataDir = sessionDir + "/" + AcpWorkspaceLayout.DATA_DIR;
        return Flux.create(emitter -> {
            AtomicReference<String> instanceRef = new AtomicReference<>();
            Map<String, String> envRef = new LinkedHashMap<>();
            java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean turnArtifactsPushed =
                    new java.util.concurrent.atomic.AtomicBoolean();
            reactor.core.Disposable keepAlive = null;
            // 只有未正常收尾（客户端断开/超时/异常）才取消引擎；正常完成不取消
            emitter.onDispose(() -> {
                if (!finished.get()) {
                    cancelQuietly(instanceRef.get(), sessionNum, envRef, root);
                }
            });
            try {
                if (snapshot == null || snapshot.getModelId() == null || snapshot.getModelId().isBlank()) {
                    throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "ACP 引擎需要选择已启用的模型");
                }
                ModelCredential credential = modelCredentialResolver.resolve(snapshot.getModelId());
                AcpRunProperties.Profile profileConfig = properties.profileOf(profile);
                EngineConfigRenderer renderer = rendererOf(profile);
                long t0 = System.currentTimeMillis();

                log.info("[acp] turn start sessionNum={} profile={} model={}",
                        sessionNum, profile, credential.modelId());
                phase(sessionNum, runId, "acp_turn_start", t0);
                // 引擎启动环境必须与会话绑定、跨轮稳定：入站头（如 API_TOKEN）每轮可能不同，
                // 一旦写进 .agentops-engine.json，桥会判定"启动环境变化"并在本轮开头重启引擎。
                // 入站头与管理页沙箱静态 env 进 .agentops-env.turn / .turn.sh，供工具桥与脚本包装读取。
                Map<String, String> engineEnv = engineStartEnv(sessionNum, dataDir);
                // 沙箱资产 env 垫底 → 请求头映射覆盖 → 会话稳定键；并用于创建容器与 turn 文件。
                Map<String, String> env = sandboxProvisioner.mergeWithSandboxEnv(snapshot,
                        HeaderEnvInjector.resolve(snapshot, inbound));
                env.putAll(engineEnv);
                envRef.putAll(env);
                Map<String, String> turnEnv = new LinkedHashMap<>(env);
                if (runId != null && !runId.isBlank()) {
                    turnEnv.put("AGENTOPS_RUN_ID", runId);
                }

                String template = profileConfig.getTemplate() == null || profileConfig.getTemplate().isBlank()
                        ? sandboxProperties.getOpencodeTemplate() : profileConfig.getTemplate();

                String prompt = appendExecWrapperHint(
                        OpenCodeAgentEngine.buildPrompt(snapshot, content,
                                StructuredOutputRules.thinkingOn(snapshot.getEnableThinking()), promptVars),
                        snapshot.getHeaderEnvInjectEnabled());

                EngineConfigContext renderContext = new EngineConfigContext(
                        workspaceNum, sessionNum, snapshot, credential, prompt, schema);
                Map<String, String> baseFiles = new LinkedHashMap<>(renderer.render(renderContext));
                baseFiles.put(AcpWorkspaceLayout.BRIDGE_SCRIPT, scriptRepository.bridgeScript());
                baseFiles.put(AcpWorkspaceLayout.TURN_SCRIPT, scriptRepository.turnScript());
                baseFiles.put(AcpWorkspaceLayout.EXEC_WRAPPER, scriptRepository.execWrapperScript());
                Map<String, String> rendererEnv = renderer.env(renderContext);
                if (!rendererEnv.isEmpty()) {
                    engineEnv.putAll(rendererEnv);
                    env.putAll(rendererEnv);
                    envRef.putAll(env);
                    turnEnv.putAll(rendererEnv);
                }
                baseFiles.put(AcpWorkspaceLayout.ENGINE_FILE, engineConfig(profileConfig, snapshot, engineEnv));
                Map<String, String> turnEnvFile = turnEnvMap(turnEnv, credential);
                baseFiles.put(AcpWorkspaceLayout.ENV_TURN_FILE, turnEnvJson(turnEnvFile));
                String turnSh = HeaderEnvInjector.renderEnvFile(turnEnvFile);
                baseFiles.put(AcpWorkspaceLayout.ENV_TURN_SH_FILE, turnSh);
                log.info("[acp] turn env artifacts written sessionNum={} shBytes={}",
                        sessionNum, turnSh == null ? 0 : turnSh.length());
                // 本地 FunctionCall MCP：脚本与工具清单必须一起落盘，否则引擎启动 MCP 会失败
                String fcToolsJson = fcToolsJson(snapshot, inbound);
                boolean includeFc = !fcToolsJson.isBlank();
                baseFiles.put(MCP_FILE, mcpServers(snapshot, inbound, includeFc, profile));
                if (includeFc) {
                    baseFiles.put(OpenCodeAgentEngine.FC_TOOLS_FILE, fcToolsJson);
                    baseFiles.put(OpenCodeAgentEngine.FC_MCP_SCRIPT, OpenCodeAgentEngine.fcMcpScript());
                }

                String staleInstanceId = null;
                for (int attempt = 0; attempt < 2; attempt++) {
                    String attemptInstanceId = null;
                    java.util.concurrent.atomic.AtomicBoolean visibleOutput =
                            new java.util.concurrent.atomic.AtomicBoolean(false);
                    try {
                        String instanceId = attempt == 0
                                ? sandboxProvisioner.ensure(SANDBOX_KEY_PREFIX, sessionNum, snapshot,
                                        env, template, null)
                                : sandboxProvisioner.rebind(SANDBOX_KEY_PREFIX, sessionNum, snapshot,
                                        env, template, staleInstanceId, null);
                        attemptInstanceId = instanceId;
                        instanceRef.set(instanceId);
                        if (keepAlive != null) {
                            keepAlive.dispose();
                        }
                        // 长任务期间容器必须持续续期，否则 10 分钟窗口到期后流被截断
                        keepAlive = sandboxKeepAlive.start(SANDBOX_KEY_PREFIX + sessionNum, instanceId);
                        turnArtifactsPushed.set(false);
                        phase(sessionNum, runId, "acp_sandbox_ready", t0);

                        // 图片附件：优先沙箱内落盘 + file:// resource_link，失败回退 Base64
                        Map<String, String> files = new LinkedHashMap<>(baseFiles);
                        AttachmentPayload attachments = attachmentPayload(
                                content, instanceId, sessionNum, env);
                        files.put(IMAGES_FILE, attachments.imagesJson());
                        files.put(ATTACHMENTS_FILE, attachments.attachmentsJson());
                        // Skill 文件树指纹：引擎只在进程启动时扫描技能目录并缓存，桥据此决定是否重启引擎
                        files.put(AcpWorkspaceLayout.SKILLS_STAMP_FILE,
                                skillStamp(files, renderer.skillPrefixes()));

                        bridgeClient.pushWorkspace(instanceId, sessionNum, env, root, files);
                        turnArtifactsPushed.set(true);
                        bridgeClient.ensureBridge(instanceId, sessionNum,
                                sandboxProperties.withLoongsuiteEnv(env), root);
                        phase(sessionNum, runId, "acp_bridge_ready", t0);

                        // 引擎侧会话是新建的（沙箱重建/续接失败）时，回灌最近历史，避免 Agent 失忆
                        if (bridgeClient.sessionIsNew(instanceId, sessionNum, env, root)) {
                            String rebuilt = withHistory(sessionNum, prompt);
                            if (!rebuilt.equals(prompt)) {
                                bridgeClient.pushWorkspace(instanceId, sessionNum, env, root,
                                        Map.of(AcpWorkspaceLayout.PROMPT_FILE, rebuilt));
                                phase(sessionNum, runId, "acp_context_rebuilt", t0);
                            }
                        }

                        final String turnInstanceId = instanceId;
                        AcpFrameTranslator translator =
                                new AcpFrameTranslator(snapshot.getName(), runId, sessionNum);
                        AtomicReference<Boolean> firstFrame = new AtomicReference<>(false);
                        AtomicReference<String> bridgeError = new AtomicReference<>();
                        bridgeClient.runTurn(turnInstanceId, sessionNum, env, root, line -> {
                                    if (line.startsWith("ERR\t")) {
                                        bridgeError.set(line.substring("ERR\t".length()));
                                        return;
                                    }
                                    // 桥的保活心跳：本轮仍在推进，转成活动帧供活跃超时与 run TTL 使用
                                    if (line.startsWith("PING\t")) {
                                        emitter.next(AgentInvokeFrame.activity());
                                        return;
                                    }
                                    if (line.startsWith("INFO\t")) {
                                        log.info("[acp] bridge info sessionNum={} {}", sessionNum,
                                                line.substring("INFO\t".length()));
                                        return;
                                    }
                                    visibleOutput.set(true);
                                    if (firstFrame.compareAndSet(false, true)) {
                                        phase(sessionNum, runId, "acp_first_frame", t0);
                                    }
                                    if (line.startsWith("FRAME\tQ\t")) {
                                        onUserInput(line, sessionNum, runId, turnInstanceId, env, root, emitter);
                                        return;
                                    }
                                    for (AgentInvokeFrame frame : translator.onLine(line)) {
                                        emitter.next(frame);
                                    }
                                });
                        if (bridgeError.get() != null) {
                            // 桥/引擎报错必须显式失败，不能静默产出空结果
                            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                                    "ACP 引擎执行失败: " + bridgeError.get());
                        }
                        for (AgentInvokeFrame frame : translator.onEnd()) {
                            emitter.next(frame);
                        }
                        phase(sessionNum, runId, "acp_turn_done", t0);
                        if (sink != null) {
                            log.warn("[acp] 结构化输出未在 ACP 通道产出，sessionNum={}", sessionNum);
                        }
                        finished.set(true);
                        emitter.complete();
                        return;
                    } catch (Exception ex) {
                        if (attempt == 0 && !visibleOutput.get()
                                && isSandboxDead(attemptInstanceId)) {
                            staleInstanceId = attemptInstanceId;
                            turnArtifactsPushed.set(false);
                            log.warn("[acp] sandbox dead before visible output, retry once "
                                            + "sessionNum={} oldId={}: {}",
                                    sessionNum, attemptInstanceId, ex.getMessage());
                            continue;
                        }
                        throw ex;
                    }
                }
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "ACP 执行失败: 沙箱重建重试耗尽");
            } catch (BusinessException ex) {
                // 桥未就绪 / runTurn 异常且桥 finally 未跑到时，平台清理含密钥 turn 文件
                if (turnArtifactsPushed.get() && instanceRef.get() != null) {
                    bridgeClient.cleanupTurnEnvFiles(instanceRef.get(), sessionNum, envRef, root);
                }
                emitter.error(ex);
            } catch (Exception ex) {
                if (turnArtifactsPushed.get() && instanceRef.get() != null) {
                    bridgeClient.cleanupTurnEnvFiles(instanceRef.get(), sessionNum, envRef, root);
                }
                emitter.error(new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "ACP 执行失败: " + ex.getMessage()));
            } finally {
                if (keepAlive != null) {
                    keepAlive.dispose();
                }
            }
        });
    }

    /**
     * headerEnv 开启时追加包装脚本调用约定；不改共享 {@link OpenCodeAgentEngine#buildPrompt}。
     *
     * @param prompt                 基础提示词
     * @param headerEnvInjectEnabled Agent 开关
     * @return 可能追加说明后的提示词
     */
    static String appendExecWrapperHint(String prompt, Boolean headerEnvInjectEnabled) {
        String base = prompt == null ? "" : prompt;
        if (!Boolean.TRUE.equals(headerEnvInjectEnabled)) {
            return base;
        }
        return base + "\n\n执行工作区内的 Python / Shell 脚本时，请使用："
                + "bash .agentops-exec.sh <命令...>，以便继承本轮注入的环境变量。"
                + "不要直接调用 python3 / bash 跑技能脚本。\n";
    }

    /**
     * 本轮 turn 环境（含模型号），同时写入 JSON 与可 source 的 shell 文件。
     *
     * @param turnEnv    已合并 header 映射 / 启动环境 / renderer / runId
     * @param credential 模型凭证
     * @return 有序 env（含 {@code OC_MODEL_ID}）
     */
    static Map<String, String> turnEnvMap(Map<String, String> turnEnv, ModelCredential credential) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (turnEnv != null) {
            merged.putAll(turnEnv);
        }
        if (credential != null && credential.modelId() != null && !credential.modelId().isBlank()) {
            merged.put("OC_MODEL_ID", credential.modelId());
        }
        return merged;
    }

    /**
     * 会话目录：{@code baseRoot/engineProfile/sessionNum}，同一卷下按引擎与会话隔离。
     * <p>
     * 会话号来自平台生成，仍做路径字符清洗，避免异常值破坏目录层级。
     *
     * @param baseRoot    沙箱内工作区挂载点
     * @param profile     引擎画像；空时按兜底画像
     * @param sessionNum  平台会话编号
     * @return 会话目录绝对路径
     */
    static String sessionDir(String baseRoot, AcpEngineProfile profile, String sessionNum) {
        if (baseRoot == null || baseRoot.isBlank()) {
            throw new IllegalArgumentException("工作区根目录为空，无法定位会话目录");
        }
        AcpEngineProfile effective = profile == null ? AcpEngineProfile.FALLBACK : profile;
        String engine = effective.name().toLowerCase(Locale.ROOT);
        String session = sessionNum == null ? "" : sessionNum.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        if (session.isEmpty()) {
            throw new IllegalArgumentException("会话编号为空，无法定位会话目录");
        }
        return baseRoot.replaceAll("/+$", "") + "/" + engine + "/" + session;
    }

    /**
     * 会话工作区根：引擎 cwd，平台配置面/运行面文件与用户产出都在这里。
     *
     * @param baseRoot    沙箱内工作区挂载点
     * @param profile     引擎画像；空时按兜底画像
     * @param sessionNum  平台会话编号
     * @return 工作区绝对路径
     */
    static String sessionWorkspaceRoot(String baseRoot, AcpEngineProfile profile, String sessionNum) {
        return sessionDir(baseRoot, profile, sessionNum) + "/workspace";
    }

    /**
     * 会话引擎数据目录：XDG_DATA_HOME，OpenCode 会话库因此落到工作区卷。
     *
     * @param baseRoot    沙箱内工作区挂载点
     * @param profile     引擎画像；空时按兜底画像
     * @param sessionNum  平台会话编号
     * @return 引擎数据目录绝对路径
     */
    static String sessionDataDir(String baseRoot, AcpEngineProfile profile, String sessionNum) {
        return sessionDir(baseRoot, profile, sessionNum) + "/" + AcpWorkspaceLayout.DATA_DIR;
    }

    /**
     * 引擎进程启动环境：只放与会话绑定、跨轮稳定的值。
     * <p>
     * 入站请求头（如 API_TOKEN）每轮可能不同，一旦进入 {@code .agentops-engine.json}，
     * 桥会判定"启动环境变化"并在本轮开头重启引擎——旧读线程会把 ENGINE_EXIT 写给当前
     * turn，直接导致整轮失败。因此这类值只写 {@code .agentops-env.turn}。
     *
     * @param sessionNum 会话编号
     * @param dataDir    引擎数据目录（XDG_DATA_HOME）
     * @return 启动环境（可变副本）
     */
    static Map<String, String> engineStartEnv(String sessionNum, String dataDir) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PYTHONUNBUFFERED", "1");
        env.put("AGENTOPS_SESSION_NUM", sessionNum);
        env.put("XDG_DATA_HOME", dataDir);
        return env;
    }

    /**
     * 计算 Skill 文件树指纹（路径 + 内容，按路径排序后 SHA-256）。
     * <p>
     * 无匹配文件时返回空串：既表示"本次不挂载技能"，也让桥在无技能时保持稳定，
     * 不会因为指纹文件缺失而反复重启引擎。
     *
     * @param files    本轮工作区文件表
     * @param prefixes Skill 目录前缀
     * @return 十六进制指纹；无 Skill 文件时为空串
     */
    static String skillStamp(Map<String, String> files, List<String> prefixes) {
        if (files == null || files.isEmpty() || prefixes == null || prefixes.isEmpty()) {
            return "";
        }
        List<String> paths = new ArrayList<>(files.keySet());
        paths.sort(String::compareTo);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            boolean matched = false;
            for (String path : paths) {
                boolean skillFile = false;
                for (String prefix : prefixes) {
                    if (prefix != null && !prefix.isEmpty() && path.startsWith(prefix)) {
                        skillFile = true;
                        break;
                    }
                }
                if (!skillFile) {
                    continue;
                }
                matched = true;
                digest.update(path.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
                digest.update(String.valueOf(files.get(path))
                        .getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return matched ? HexFormat.of().formatHex(digest.digest()) : "";
        } catch (Exception ex) {
            log.warn("[acp] Skill 指纹计算失败，按无技能处理: {}", ex.getMessage());
            return "";
        }
    }

    /**
     * 阶段打点：与 HTTP 通道的 timing 口径一致，便于灰度期对比首帧延迟。
     */
    private static void phase(String sessionNum, String runId, String name, long startedAt) {
        log.info("[acp][timing] sessionNum={} runId={} phase={} elapsedMs={}",
                sessionNum, runId, name, System.currentTimeMillis() - startedAt);
    }

    private boolean isSandboxDead(String instanceId) {
        return instanceId != null && !instanceId.isBlank()
                && !sandboxProvisioner.isAlive(instanceId);
    }

    private void cancelQuietly(String instanceId, String sessionNum, Map<String, String> env, String root) {
        if (instanceId == null || instanceId.isBlank()) {
            return;
        }
        try {
            bridgeClient.cancel(instanceId, sessionNum, env, root);
            log.info("[acp] 已请求取消 sessionNum={}", sessionNum);
        } catch (Exception ex) {
            log.warn("[acp] 取消失败 sessionNum={}: {}", sessionNum, ex.getMessage());
        }
    }

    /**
     * 处理桥回传的表单请求：建单 → 下发帧 → 阻塞等待 → 回推答案。
     */
    private void onUserInput(String line, String sessionNum, String runId, String instanceId,
                             Map<String, String> env, String root, FluxSink<AgentInvokeFrame> emitter) {
        try {
            String payload = line.substring("FRAME\tQ\t".length());
            Map<?, ?> body = objectMapper.readValue(payload, Map.class);
            String corrId = String.valueOf(body.get("corrId"));
            Map<String, Object> form = new LinkedHashMap<>();
            Object formNode = body.get("form");
            if (formNode instanceof Map<?, ?> map) {
                map.forEach((k, v) -> form.put(String.valueOf(k), v));
            }
            ToolUseBlock toolCall = ToolUseBlock.builder()
                    .id("acp-" + corrId)
                    .name(RequestUserInputTool.NAME)
                    .input(form)
                    .build();
            UserInputHitlService.Pending pending =
                    userInputHitlService.register(sessionNum, runId, corrId, toolCall, form);
            emitter.next(AgentInvokeFrame.userInputRequired(UserInputRequiredEvent.builder()
                    .runId(runId)
                    .sessionId(sessionNum)
                    .requestId(pending.getRequestId())
                    .replyId(corrId)
                    .toolCallId(toolCall.getId())
                    .toolName(RequestUserInputTool.NAME)
                    .form(form)
                    .build()));
            UserInputHitlService.Answer answer = userInputHitlService
                    .awaitAnswer(pending.getRequestId())
                    .block(properties.getHitlTimeout());
            if (answer == null) {
                bridgeClient.reply(instanceId, sessionNum, env, root, corrId, "cancel", Map.of());
                emitter.next(AgentInvokeFrame.userInputRejected(Map.of("requestId", pending.getRequestId())));
                return;
            }
            bridgeClient.reply(instanceId, sessionNum, env, root, corrId,
                    answer.getAction(), answer.getValues());
            emitter.next(AgentInvokeFrame.userInputAccepted(Map.of(
                    "requestId", pending.getRequestId(), "action", answer.getAction())));
        } catch (Exception ex) {
            log.warn("[acp] 表单处理失败: {}", ex.getMessage());
        }
    }

    /**
     * 上下文重建：把最近若干轮历史拼成本轮 prompt 的前缀。
     * <p>
     * 只回灌文本，不回灌工具调用明细，避免 token 爆炸与语义污染。
     *
     * @param sessionNum 会话编号
     * @param prompt     本轮 prompt
     * @return 带历史前缀的 prompt；无历史时原样返回
     */
    private String withHistory(String sessionNum, String prompt) {
        try {
            List<ink.garry.rd.agent.ws.domain.session.Message> messages =
                    sessionReadGateway.listRecentMessages(sessionNum, HISTORY_LIMIT + 1);
            if (messages == null || messages.isEmpty()) {
                return prompt;
            }
            // 本轮用户消息在运行前已落库，回灌时要剔除，否则 prompt 里会重复一遍
            List<ink.garry.rd.agent.ws.domain.session.Message> history = new ArrayList<>(messages);
            if (!history.isEmpty()) {
                ink.garry.rd.agent.ws.domain.session.Message last = history.get(history.size() - 1);
                if (last.getRole() != null && "USER".equalsIgnoreCase(last.getRole().name())) {
                    history.remove(history.size() - 1);
                }
            }
            if (history.isEmpty()) {
                return prompt;
            }
            StringBuilder prefix = new StringBuilder("以下是本会话此前的对话记录，请据此保持上下文连贯：\n");
            for (ink.garry.rd.agent.ws.domain.session.Message message : history) {
                if (message == null || message.getContent() == null || message.getContent().isBlank()) {
                    continue;
                }
                String role = message.getRole() == null ? "user" : message.getRole().name().toLowerCase();
                if (!"user".equals(role) && !"assistant".equals(role)) {
                    continue;
                }
                prefix.append(role).append(": ").append(message.getContent().trim()).append('\n');
            }
            if (prefix.length() <= 40) {
                return prompt;
            }
            log.info("[acp] 上下文重建 sessionNum={} messages={}", sessionNum, history.size());
            return prefix.append("\n---\n\n").append(prompt).toString();
        } catch (Exception ex) {
            log.warn("[acp] 上下文重建失败，按无历史运行: {}", ex.getMessage());
            return prompt;
        }
    }

    /**
     * 图片附件 → 本轮 prompt 附件载荷。
     * <p>
     * 只处理图片；文档类附件仍由平台既有能力处理，不进 prompt。
     * 默认在沙箱本地落盘后以 {@code file://} resource_link 注入（OpenCode 读取后按图片附加）；
     * 目录非法、预签名失败或下载失败时回退 Base64 内联，保证功能不因出网故障中断。
     *
     * @param content    本轮输入
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @return 图片与附件描述（各自为 JSON 数组）
     */
    private AttachmentPayload attachmentPayload(NormalizedInvokeContent content, String instanceId,
                                                String sessionNum, Map<String, String> env) {
        List<ImageAttachment> images = imageAttachments(content);
        if (images.isEmpty()) {
            return new AttachmentPayload("[]", "[]");
        }
        if (properties.getAttachmentTransport() != AcpRunProperties.AttachmentTransport.BASE64) {
            AttachmentPayload linked = fileLinkPayload(images, instanceId, sessionNum, env);
            if (linked != null) {
                log.info("[acp] 附件按 file-link 注入 sessionNum={} count={}", sessionNum, images.size());
                return linked;
            }
            log.warn("[acp] 附件 file-link 注入失败，回退 Base64 sessionNum={} count={}",
                    sessionNum, images.size());
        }
        return base64Payload(images);
    }

    private List<ImageAttachment> imageAttachments(NormalizedInvokeContent content) {
        List<ImageAttachment> images = new ArrayList<>();
        if (content == null || !content.hasAttachments()) {
            return images;
        }
        for (NormalizedInvokeContent.AttachmentRef ref : content.getAttachments()) {
            if (ref == null || ref.getFileId() == null) {
                continue;
            }
            boolean isImage = ref.getKind() == null
                    || ref.getKind() == ink.garry.rd.agent.ws.domain.attachment.valueobject.AttachmentKind.IMAGE;
            if (!isImage) {
                continue;
            }
            if (ref.getSize() != null && ref.getSize() > IMAGE_MAX_BYTES) {
                log.warn("[acp] 跳过图片附件 fileId={} size={}", ref.getFileId(), ref.getSize());
                continue;
            }
            images.add(new ImageAttachment(ref.getFileId(), ref.getName(),
                    ref.getMimeType() == null ? "image/png" : ref.getMimeType()));
        }
        return images;
    }

    /**
     * 沙箱内按预签名链接落盘，并以 {@code file://} resource_link 注入。
     *
     * @return 成功时的载荷；目录非法 / 预签名失败 / 下载失败时返回 {@code null}（调用方回退 Base64）
     */
    private AttachmentPayload fileLinkPayload(List<ImageAttachment> images, String instanceId,
                                              String sessionNum, Map<String, String> env) {
        String dir = properties.getAttachmentDir();
        if (dir == null || !dir.startsWith("/") || !dir.matches("[A-Za-z0-9/_.-]+")) {
            log.warn("[acp] 附件目录非法，跳过 file-link: {}", dir);
            return null;
        }
        String base = dir.endsWith("/") ? dir.substring(0, dir.length() - 1) : dir;
        Map<String, String> downloads = new LinkedHashMap<>();
        List<Map<String, Object>> links = new ArrayList<>();
        try {
            for (ImageAttachment image : images) {
                String fileName = attachmentFileName(image.fileId(), image.mimeType());
                String path = base + "/" + fileName;
                downloads.put(path, ossObjectGateway.generateDownloadUrl(image.fileId()));
                Map<String, Object> link = new LinkedHashMap<>();
                link.put("name", attachmentDisplayName(image.name(), fileName));
                link.put("uri", "file://" + path);
                link.put("mimeType", image.mimeType());
                links.add(link);
            }
            if (!bridgeClient.materializeAttachments(instanceId, sessionNum, env, downloads,
                    IMAGE_MAX_BYTES)) {
                return null;
            }
            return new AttachmentPayload("[]", objectMapper.writeValueAsString(links));
        } catch (Exception ex) {
            log.warn("[acp] 附件链接注入异常 sessionNum={}: {}", sessionNum, ex.getMessage());
            return null;
        }
    }

    private AttachmentPayload base64Payload(List<ImageAttachment> images) {
        List<Map<String, Object>> payload = new ArrayList<>();
        for (ImageAttachment image : images) {
            try {
                byte[] bytes = ossObjectGateway.downloadBytes(image.fileId());
                if (bytes == null || bytes.length == 0 || bytes.length > IMAGE_MAX_BYTES) {
                    log.warn("[acp] 跳过图片附件 fileId={} size={}", image.fileId(),
                            bytes == null ? 0 : bytes.length);
                    continue;
                }
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("mimeType", image.mimeType());
                one.put("data", java.util.Base64.getEncoder().encodeToString(bytes));
                payload.add(one);
            } catch (Exception ex) {
                log.warn("[acp] 图片附件读取失败 fileId={}: {}", image.fileId(), ex.getMessage());
            }
        }
        try {
            return new AttachmentPayload(objectMapper.writeValueAsString(payload), "[]");
        } catch (Exception ex) {
            return new AttachmentPayload("[]", "[]");
        }
    }

    /** 沙箱内确定性文件名：fileId 哈希 + 按 MIME 推断的扩展名，避免重名与路径注入。 */
    static String attachmentFileName(String fileId, String mimeType) {
        return sha256Hex(fileId).substring(0, 32) + "." + attachmentExtension(mimeType);
    }

    static String attachmentExtension(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            return "png";
        }
        String lower = mimeType.toLowerCase(java.util.Locale.ROOT);
        if (!lower.startsWith("image/")) {
            return "bin";
        }
        String subtype = lower.substring("image/".length());
        String ext = switch (subtype) {
            case "jpeg", "jpg" -> "jpg";
            case "png" -> "png";
            case "webp" -> "webp";
            case "gif" -> "gif";
            default -> subtype.replaceAll("[^a-z0-9]", "");
        };
        return ext.isBlank() ? "bin" : ext;
    }

    /** resource_link 的展示名：去掉路径分隔等不安全字符，空则用沙箱文件名。 */
    static String attachmentDisplayName(String name, String fallback) {
        if (name == null || name.isBlank()) {
            return fallback;
        }
        String safe = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").replaceFirst("^\\.+", "");
        if (safe.isBlank()) {
            return fallback;
        }
        return safe.length() <= 80 ? safe : safe.substring(0, 80);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private record ImageAttachment(String fileId, String name, String mimeType) {
    }

    private record AttachmentPayload(String imagesJson, String attachmentsJson) {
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

    private String fcToolsJson(AgentDTO.ConfigSnapshot snapshot, Map<String, String> inbound) {
        try {
            return toolBridgeService.fcToolsJson(snapshot, inbound);
        } catch (Exception ex) {
            log.warn("[acp] 工具清单构建失败，按无 FunctionCall 工具运行: {}", ex.getMessage());
            return "";
        }
    }

    /**
     * 平台工具 → ACP mcpServers。
     * <p>
     * 远程 MCP 直连。非 OpenCode 画像的 FunctionCall 由本地 stdio MCP 承载，{@code command} 为字符串、
     * {@code args} 为字符串数组。OpenCode 的本地 FunctionCall 只写在 {@code opencode.json}
     * （{@code mcp.servers}，{@code command} 为数组，{@code codemode} 为 false），不放进 {@code session/new}，
     * 避免运行时注册覆盖文件里的直接工具名。
     *
     * @param includeFc 是否存在可用的本地 FunctionCall 工具
     * @param profile   当前引擎画像
     */
    private String mcpServers(AgentDTO.ConfigSnapshot snapshot, Map<String, String> inbound,
                              boolean includeFc, AcpEngineProfile profile) {
        List<Map<String, Object>> servers = new ArrayList<>();
        boolean fcIncluded = false;
        try {
            for (AgentDTO.ConfigSnapshot.ToolRef ref : OpenCodeToolBridgeService.resolveToolRefs(snapshot)) {
                ToolDTO tool = toolQueryService.findByNum(ref.getToolNum());
                if (tool == null) {
                    continue;
                }
                if (OpenCodeToolBridgeService.isRemoteMcp(tool)) {
                    ToolRunnerFactory.RemoteMcpEndpoint endpoint =
                            toolRunnerFactory.resolveRemoteMcpEndpoint(tool, inbound);
                    if (endpoint == null || endpoint.url() == null || endpoint.url().isBlank()) {
                        continue;
                    }
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("name", ref.getToolNum());
                    one.put("type", "http");
                    one.put("url", endpoint.url());
                    if (endpoint.headers() != null && !endpoint.headers().isEmpty()) {
                        one.put("headers", endpoint.headers());
                    }
                    servers.add(one);
                } else if (includeFc && !fcIncluded && profile != AcpEngineProfile.OPENCODE) {
                    Map<String, Object> local = new LinkedHashMap<>();
                    local.put("name", OpenCodeAgentEngine.FC_MCP_NAME);
                    local.put("command", "python3");
                    local.put("args", List.of(OpenCodeAgentEngine.FC_MCP_SCRIPT));
                    servers.add(local);
                    fcIncluded = true;
                }
            }
            return objectMapper.writeValueAsString(servers);
        } catch (Exception ex) {
            log.warn("[acp] 工具注入构建失败，按无工具运行: {}", ex.getMessage());
            return "[]";
        }
    }

    /** 引擎启动描述：命令、参数、启动环境与桥策略。 */
    private String engineConfig(AcpRunProperties.Profile profileConfig, AgentDTO.ConfigSnapshot snapshot,
                                Map<String, String> env) {
        try {
            Map<String, Object> config = new HashMap<>();
            config.put("command", profileConfig.getCommand());
            config.put("args", profileConfig.getArgs());
            Map<String, String> merged = new HashMap<>(profileConfig.getEnv());
            merged.putAll(env);
            appendBridgeRuntimeEnv(merged, agentEngineProperties);
            config.put("env", merged);
            config.put("idleTimeoutSeconds", properties.getBridgeIdleTimeout().toSeconds());
            config.put("startupTimeoutSeconds", properties.getBridgeStartTimeout().toSeconds());
            config.put("heartbeatIntervalSeconds", properties.getTurnHeartbeatInterval().toSeconds());
            config.put("subagentTailIdleSeconds",
                    Math.max(5, properties.getSubagentTailIdleTimeout().toSeconds()));
            config.put("subagentTailMaxSeconds",
                    Math.max(30, properties.getSubagentTailMaxDuration().toSeconds()));
            config.put("subagentTailSettleSeconds",
                    Math.max(0, properties.getSubagentTailSettle().toSeconds()));
            config.put("userFormInput", Boolean.TRUE.equals(snapshot.getEnableUserFormInput()));
            return objectMapper.writeValueAsString(config);
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "引擎启动描述生成失败: " + ex.getMessage());
        }
    }

    /**
     * 补齐桥与本地 MCP 子进程需要的运行时环境。
     * <p>
     * 引擎进程是本地 MCP 的父进程，环境在这里注入后子进程才能回调 agent-be 工具桥。
     * 这些值来自服务配置、跨轮稳定；调用方已显式声明的同名变量优先。
     *
     * @param env       引擎启动环境（会被就地修改）
     * @param engineProps 工具桥配置
     */
    static void appendBridgeRuntimeEnv(Map<String, String> env, AgentEngineProperties engineProps) {
        String base = engineProps.getBridgeBaseUrl();
        if (base != null && !base.isBlank()) {
            env.putIfAbsent("AGENTOPS_BRIDGE_BASE_URL", base.trim().replaceAll("/+$", ""));
        }
        String token = engineProps.getBridgeToken();
        if (token != null && !token.isBlank()) {
            env.putIfAbsent("AGENTOPS_BRIDGE_TOKEN", token.trim());
        }
        env.putIfAbsent("AGENTOPS_TOOL_TIMEOUT_SECONDS",
                String.valueOf(Math.max(30, engineProps.getToolTimeout().toSeconds())));
    }

    /**
     * 每轮环境变量 JSON，桥可重写 .agentops-env.turn 供工具桥读取。
     *
     * @param turnEnv 已含 {@code OC_MODEL_ID} 的本轮 env
     * @return JSON 对象字符串
     */
    private String turnEnvJson(Map<String, String> turnEnv) {
        try {
            return objectMapper.writeValueAsString(turnEnv == null ? Map.of() : turnEnv);
        } catch (Exception ex) {
            return "{}";
        }
    }
}
