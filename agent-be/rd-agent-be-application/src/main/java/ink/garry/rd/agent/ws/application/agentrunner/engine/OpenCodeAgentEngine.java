package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agent.StructuredOutputRules;
import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.RequestUserInputTool;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.application.common.prompt.SysPromptVariableSubstitutor;
import ink.garry.rd.agent.ws.application.sandbox.SandboxQueryService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxKeepAliveService;
import ink.garry.rd.agent.ws.application.sandbox.SessionSandboxProvisioner;
import ink.garry.rd.agent.ws.application.skill.SkillQueryService;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxDetailDTO;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.client.agent.OpenCodeContextSetting;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRequiredEvent;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.tool.dto.ToolDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.OpenCodeContextConfig;
import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentengine.AcpScriptRepository;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import ink.garry.rd.agent.ws.infra.common.util.HttpHeaderUtil;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredentialResolver;
import ink.garry.rd.agent.ws.infra.skill.agentscope.AgentScopeSkillRepositoryAdapter;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatUsage;
import io.agentscope.core.skill.AgentSkill;
import io.agentscope.core.tool.AgentTool;
import jakarta.annotation.Resource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

/**
 * 在 Agent Sandbox 的 OpenCode 模板里跑一轮，并把输出翻译成现有事件。
 */
@Slf4j
@Component
public class OpenCodeAgentEngine {

    private static final String SANDBOX_KEY = "opencode:sandbox:";
    /** 会话已落盘的静态资产指纹：instanceId|hash，命中则首问后只更新 prompt。 */
    private static final String PREPARED_KEY = "opencode:prepared:";
    /** 会话实例已完成 provider 短预热：值为 instanceId。 */
    private static final String WARMED_KEY = "opencode:warmed:";
    /** 会话异步预热进行中：值固定为 1，供首问短暂等待。 */
    private static final String PREFETCHING_KEY = "opencode:prefetching:";
    /** 会话已有真实用户调用在跑：dummy warmup 应避让，避免抢占首问。 */
    private static final String INVOKING_KEY = "opencode:invoking:";
    /** 会话工作区落盘互斥：prefetch / invoke 不得并发写 bundle。 */
    private static final String PREPARE_LOCK_KEY = "opencode:prepare-lock:";
    /** 打包脚本版本；改 turn/serve/warmup/exec-wrapper 脚本时递增，迫使重新落盘。 */
    static final String WORKSPACE_SCRIPT_VERSION = "v20-exec-wrapper";
    private static final long PREPARE_LOCK_WAIT_SECONDS = 60L;
    private static final long PREPARE_LOCK_LEASE_SECONDS = 180L;
    static final String BUNDLE_FILE = ".agentops-bundle.json";
    /** 每轮写入的结构化输出 Schema；空内容表示本轮不要求结构化。 */
    static final String SCHEMA_FILE = ".agentops-schema.json";
    /** OpenCode 读取的模型密钥文件，不出现在执行命令里。 */
    static final String MODEL_KEY_FILE = ".agentops-model-key";
    static final String SERVER_PASSWORD_FILE = ".agentops-server-password";
    /** 会话级环境变量文件：serve 启动时 source，使常驻进程及其子进程继承。 */
    static final String ENV_FILE = ".agentops-env";
    /**
     * 每轮环境变量文件（JSON）：与 ACP 通道同名同格式，供本地 FC MCP 在每次 tools/call 时读取，
     * 从而拿到本轮注入的会话号 / 桥参数 / 请求头映射 env，而不是依赖 serve 启动时的静态环境。
     */
    static final String ENV_TURN_FILE = ".agentops-env.turn";
    static final String FC_TOOLS_FILE = ".agentops-fc-tools.json";
    static final String FC_MCP_SCRIPT = ".agentops-fc-mcp.py";
    /** 含密钥 / 请求头映射值的文件：落盘与刷新后统一收敛为仅属主可读写。 */
    static final Set<String> SECRET_FILES =
            Set.of(ENV_FILE, ENV_TURN_FILE, AcpWorkspaceLayout.ENV_TURN_SH_FILE,
                    MODEL_KEY_FILE, SERVER_PASSWORD_FILE);
    /** 工作区文件内容指纹（按实例+会话），用于跳过内容未变的重复写入。 */
    private static final String FILE_STATE_KEY = "opencode:files:";
    /** 每轮都会变的文件：只含这些时走单文件写入，不重打包 bundle。 */
    private static final Set<String> PER_TURN_FILES =
            Set.of(".agentops-prompt.txt", SCHEMA_FILE, ENV_FILE, FC_TOOLS_FILE);
    static final String PROVIDER_ID = "agentops";
    /** 内部标记：标识 OpenCode 流式帧，供 SegmentAccumulator 按增量累积（不改变对外事件结构）。 */
    static final String ENGINE_META_KEY = "agentops.engine";
    static final String ENGINE_OPENCODE = "opencode";
    static final String FC_MCP_NAME = "agentops_fc";
    /** OpenCode 项目级 Skill 目录（相对工作区根）。 */
    static final String SKILL_DIR = ".opencode/skill/";
    /** AgentScope 资源约定：二进制内容以该前缀承载 Base64 串。 */
    private static final String AGENT_RESOURCE_BASE64_PREFIX = "base64:";
    /** 预热用短 prompt：单独 OpenCode session，不写进用户 `.agentops-oc-session`。 */
    static final String WARMUP_PROMPT = "ok";
    private static final int SERVE_PORT = 4096;
    private static final Duration HITL_TIMEOUT = Duration.ofMinutes(30);
    private static final long PREFETCH_WAIT_MAX_MS = 12000;
    private static final long PREFETCH_WAIT_INTERVAL_MS = 200;
    private static final long WARMUP_QUIET_WINDOW_MS = 1500;

    @Resource
    private SandboxContainerGateway sandboxContainerGateway;
    @Resource
    private OpenSandboxExecBridge execBridge;
    @Resource
    private SandboxProperties sandboxProperties;
    @Resource
    private SandboxQueryService sandboxQueryService;
    @Resource
    private SessionSandboxKeepAliveService sandboxKeepAlive;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private SkillQueryService skillQueryService;
    @Resource
    private ObjectMapper objectMapper;
    @Resource
    private ModelCredentialResolver modelCredentialResolver;
    @Resource
    private UserInputHitlService userInputHitlService;
    @Resource
    private OpenCodePoolWarmupService poolWarmupService;
    @Resource
    private OpenCodeToolBridgeService toolBridgeService;
    @Resource
    private AgentScopeSkillRepositoryAdapter agentScopeSkillRepositoryAdapter;
    @Resource
    private ToolQueryService toolQueryService;
    @Resource
    private ToolRunnerFactory toolRunnerFactory;
    /** 装配依赖：ACP/Native 共用的脚本仓库（包装入口 .agentops-exec.sh） */
    @Resource
    private AcpScriptRepository acpScriptRepository;
    @Resource
    private AgentEngineProperties agentEngineProperties;
    @Resource
    private SessionSandboxProvisioner sessionSandboxProvisioner;

    /**
     * 在请求线程抓取入站头并落 Redis（异步 prefetch / 工具桥复用）。
     *
     * @param sessionNum 会话编号
     * @param snapshot   配置快照（可空）
     */
    public void rememberInboundHeaders(String sessionNum, AgentDTO.ConfigSnapshot snapshot) {
        Map<String, String> headers = HttpHeaderUtil.getHeaderMap();
        toolBridgeService.storeInboundHeaders(sessionNum, headers);
        // snapshot 参数预留：未来可按开关裁剪存储字段
    }

    /**
     * 在请求线程同步标记「预热进行中」，避免 createSession 后立刻 invoke 误判 idle 抢跑。
     *
     * @param sessionNum 会话编号
     */
    public void markPrefetching(String sessionNum) {
        if (sessionNum == null || sessionNum.isBlank()) {
            return;
        }
        redissonClient.getBucket(PREFETCHING_KEY + sessionNum)
                .set("1", Duration.ofMinutes(Math.max(1L, sandboxProperties.getTtlMinutes())));
    }

    /**
     * 会话创建后异步预热：领沙箱、落真配置、reload + dummy prompt。
     * <p>
     * 须在用户首问前尽量跑完；已预热则立刻返回。失败只打日志。
     *
     * @param agent        已发布配置（含模型）
     * @param sessionNum   会话编号
     * @param operatorId   操作人
     * @param workspaceNum 工作空间
     */
    public void prefetchWarmup(AgentDTO agent, String sessionNum, String operatorId, String workspaceNum) {
        if (agent == null || agent.getConfigSnapshot() == null
                || agent.getConfigSnapshot().getModelId() == null
                || agent.getConfigSnapshot().getModelId().isBlank()) {
            return;
        }
        RBucket<String> prepared = redissonClient.getBucket(PREPARED_KEY + sessionNum);
        RBucket<String> prefetching = redissonClient.getBucket(PREFETCHING_KEY + sessionNum);
        // 工作区已落盘则跳过；勿用 WARMED_KEY（温池领取也会误设）
        if (prepared.get() != null && !prepared.get().isBlank()) {
            log.info("[opencode] prefetch skip already prepared sessionNum={}", sessionNum);
            prefetching.delete();
            return;
        }
        prefetching.set("1", Duration.ofMinutes(Math.max(1L, sandboxProperties.getTtlMinutes())));
        TimingCtx timing = new TimingCtx(sessionNum, "prefetch");
        timing.phase("prefetch_start");
        reactor.core.Disposable keepAlive = null;
        try {
            ModelCredential credential = modelCredentialResolver.resolve(agent.getConfigSnapshot().getModelId());
            Map<String, String> env = new LinkedHashMap<>();
            env.put("OPENCODE_THINKING", "off");
            mergeRuntimeEnv(sessionNum, agent.getConfigSnapshot(), env);
            String instanceId = ensureSandbox(sessionNum, agent.getConfigSnapshot(), env, credential, timing);
            keepAlive = sandboxKeepAlive.start(SANDBOX_KEY + sessionNum, instanceId);
            String root = sandboxProperties.resolveWorkspaceRoot();
            // 空 prompt 占位；真正预热由 maybeWarmProvider 独立 session 完成
            prepareWorkspace(instanceId, sessionNum, root, workspaceNum, agent.getConfigSnapshot(),
                    credential, "", null, env, timing);
            timing.phase("prefetch_done");
        } catch (Exception ex) {
            timing.phase("prefetch_error msg=" + ex.getMessage());
            log.warn("[opencode] prefetch warmup failed sessionNum={}: {}", sessionNum, ex.getMessage());
        } finally {
            if (keepAlive != null) {
                keepAlive.dispose();
            }
            prefetching.delete();
        }
    }

    /**
     * @param agent       已按版本装好的 Agent
     * @param content     本轮输入
     * @param sessionNum  会话编号
     * @param operatorId  操作人
     * @param workspaceNum 工作空间
     * @param runId       运行编号，可空
     * @param schema      结构化输出的 Schema，可空
     * @param sink        同步结构化结果，可空
     * @param promptVars  系统提示词变量，可空；平台侧先替换再下发
     * @return 现有帧
     */
    public Flux<AgentInvokeFrame> run(AgentDTO agent, NormalizedInvokeContent content, String sessionNum,
                                      String operatorId, String workspaceNum, String runId,
                                      JsonNode schema, AtomicReference<StructuredInvokeVO> sink,
                                      Map<String, String> promptVars) {
        // 请求线程抓头，再进异步 Flux
        rememberInboundHeaders(sessionNum, agent == null ? null : agent.getConfigSnapshot());
        return Flux.create(emitter -> {
            try {
                TurnStream turn = invoke(agent, content, sessionNum, operatorId, workspaceNum, runId, schema,
                        promptVars, emitter);
                if (sink != null) {
                    sink.set(StructuredInvokeVO.builder()
                            .sessionNum(sessionNum)
                            .runId(runId)
                            .json(turn.structured() != null ? turn.structured() : parseJson(turn.text()))
                            .usage(toStructuredUsage(turn.usage()))
                            .build());
                }
                // 与默认引擎一致：AGENT_RESULT 与本轮 REASONING 共用 message.id，并尽量带回 usage
                Msg.Builder result = Msg.builder()
                        .id(turn.messageId())
                        .role(MsgRole.ASSISTANT)
                        .textContent(turn.text());
                if (turn.agentName() != null && !turn.agentName().isBlank()) {
                    result.name(turn.agentName());
                }
                if (turn.usage() != null) {
                    result.usage(turn.usage());
                }
                emitter.next(AgentInvokeFrame.agent(new Event(EventType.AGENT_RESULT, result.build(), true)));
                emitter.complete();
            } catch (BusinessException ex) {
                emitter.error(ex);
            } catch (Exception ex) {
                emitter.error(new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "OpenCode 执行失败: " + ex.getMessage()));
            }
        });
    }

    private TurnStream invoke(AgentDTO agent, NormalizedInvokeContent content, String sessionNum,
                              String operatorId, String workspaceNum, String runId, JsonNode schema,
                              Map<String, String> promptVars, FluxSink<AgentInvokeFrame> emitter) {
        AgentDTO.ConfigSnapshot snapshot = agent.getConfigSnapshot();
        if (snapshot == null || snapshot.getModelId() == null || snapshot.getModelId().isBlank()) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "OpenCode 需要选择已启用的模型");
        }
        ModelCredential credential = modelCredentialResolver.resolve(snapshot.getModelId());
        boolean thinkingOn = snapshot.getEnableThinking() == null
                || Boolean.TRUE.equals(snapshot.getEnableThinking());
        boolean userInputOn = Boolean.TRUE.equals(snapshot.getEnableUserFormInput());
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENCODE_THINKING", thinkingOn ? "on" : "off");
        mergeRuntimeEnv(sessionNum, snapshot, env);
        TimingCtx timing = new TimingCtx(sessionNum, runId);
        RBucket<String> invoking = redissonClient.getBucket(INVOKING_KEY + sessionNum);
        invoking.set("1", Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
        timing.phase("invoke_start");
        TurnStream turn = null;
        reactor.core.Disposable keepAlive = null;
        try {
            awaitPrefetchWarmup(sessionNum, timing);
            String root = sandboxProperties.resolveWorkspaceRoot();
            String prompt = buildPrompt(snapshot, content, thinkingOn, promptVars);
            Map<String, String> turnEnv = new LinkedHashMap<>(env);
            turnEnv.put("OC_MODEL_ID", credential.modelId());
            turnEnv.put("OC_THINKING", thinkingOn ? "on" : "off");
            turnEnv.put("OC_USER_INPUT", userInputOn ? "on" : "off");
            turnEnv.put("PYTHONUNBUFFERED", "1");
            turnEnv.put("AGENTOPS_SESSION_NUM", sessionNum);
            if (runId != null && !runId.isBlank()) {
                turnEnv.put("AGENTOPS_RUN_ID", runId);
            }
            putBridgeEnv(turnEnv);
            String agentName = agent.getName() != null ? agent.getName()
                    : (snapshot.getName() != null ? snapshot.getName() : null);
            String staleInstanceId = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                String attemptInstanceId = null;
                AtomicBoolean outputEmitted = new AtomicBoolean(false);
                try {
                    String instanceId = attempt == 0
                            ? ensureSandbox(sessionNum, snapshot, env, credential, timing)
                            : rebindSandbox(sessionNum, snapshot, env, credential, timing, staleInstanceId);
                    attemptInstanceId = instanceId;
                    if (keepAlive != null) {
                        keepAlive.dispose();
                    }
                    // 长任务期间容器必须持续续期，否则 10 分钟窗口到期后流被截断
                    keepAlive = sandboxKeepAlive.start(SANDBOX_KEY + sessionNum, instanceId);
                    prepareWorkspace(instanceId, sessionNum, root, workspaceNum, snapshot, credential,
                            prompt, schema, env, timing);
                    // 每轮 env 落盘：本地 FC MCP 每次 tools/call 读取，保证 FunctionCall 拿到本轮会话号/桥参数/
                    // 请求头映射与沙箱静态 env；不重启 serve，避免长会话因 env 变化中断
                    writeTurnEnvFile(instanceId, sessionNum, root, turnEnv, timing);
                    turn = readEventStream(instanceId, sessionNum, runId, turnEnv, root, agentName,
                            thinkingOn, userInputOn, emitter, timing, outputEmitted);
                    timing.phase("turn_done chars=" + (turn.text() == null ? 0 : turn.text().length()));
                    // 首问成功即标记实例+模型已热，供同实例后续会话跳过 dummy
                    poolWarmupService.markInstanceWarmed(instanceId, credential);
                    break;
                } catch (Exception ex) {
                    if (attempt == 0 && !outputEmitted.get() && isSandboxDead(attemptInstanceId)) {
                        staleInstanceId = attemptInstanceId;
                        log.warn("[opencode] sandbox dead before output, retry once "
                                        + "sessionNum={} oldId={}: {}",
                                sessionNum, attemptInstanceId, ex.getMessage());
                        continue;
                    }
                    throw ex;
                }
            }
            if (turn == null) {
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "OpenCode 执行失败: 沙箱重建重试耗尽");
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "OpenCode 执行失败: " + ex.getMessage());
        } finally {
            if (keepAlive != null) {
                keepAlive.dispose();
            }
            invoking.delete();
        }
        if (schema != null && turn.structured() == null && parseJsonOrNull(turn.text()) == null) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), StructuredOutputRules.SCHEMA_INVALID);
        }
        return turn;
    }

    /**
     * 前台跑 turn：OpenCode SSE 每出一帧 → 脚本 {@code stdout.write+flush} 一行 →
     * ACS {@code execStreaming} 回调 → 调试台/开放立刻打一帧（1:1，不再二次拆字、不再远程整文件 poll）。
     */
    private TurnStream readEventStream(String instanceId, String sessionNum, String runId,
                                       Map<String, String> env, String root, String agentName,
                                       boolean thinkingOn, boolean userInputOn,
                                       FluxSink<AgentInvokeFrame> emitter, TimingCtx timing,
                                       AtomicBoolean outputEmitted)
            throws Exception {
        String quoted = shellQuote(root);
        StringBuilder pending = new StringBuilder();
        StringBuilder failure = new StringBuilder();
        StreamEmitState state = new StreamEmitState(agentName, thinkingOn);
        HitlStreamContext hitl = new HitlStreamContext(instanceId, sessionNum, runId, env, root, userInputOn);
        boolean[] finished = {false};
        // 清旧日志与跑 turn 合并为一次远程调用，少一次 envd 往返；turn 结束即删本轮 env 文件
        // （密钥/请求头映射不留在工作区），失败或中断也尽量清理
        String runTurn = "cd " + quoted
                + " && rm -f .agentops-live.log .agentops-turn.err"
                + " && { chmod 600 .agentops-env .agentops-env.turn .agentops-env.turn.sh 2>/dev/null || true;"
                + " PYTHONUNBUFFERED=1 python3 -u .agentops-turn.py; __rc=$?;"
                + " rm -f .agentops-env.turn .agentops-env.turn.sh; exit $__rc; }";
        timing.phase("exec_streaming_start");
        execBridge.execStreaming(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(),
                runTurn,
                chunk -> {
                    if (chunk == null || chunk.isEmpty() || finished[0]) {
                        return;
                    }
                    pending.append(chunk);
                    int nl;
                    while ((nl = pending.indexOf("\n")) >= 0) {
                        String line = pending.substring(0, nl).trim();
                        pending.delete(0, nl + 1);
                        if ("Z".equals(line)) {
                            finished[0] = true;
                            return;
                        }
                        if ("H".equals(line)) {
                            // OpenCode server 心跳：长工具期间维持 run 活跃
                            emitter.next(AgentInvokeFrame.activity());
                            continue;
                        }
                        if (outputEmitted != null && !line.isEmpty()
                                && !line.startsWith("M\t") && !line.startsWith("U\t")
                                && !line.startsWith("S\t") && !line.startsWith("F\t")) {
                            outputEmitted.set(true);
                        }
                        applyStreamLine(line, state, failure, hitl, emitter, timing);
                    }
                });
        if (!failure.isEmpty()) {
            // 对齐默认引擎：执行失败时已完成的调用也要把 usage 带给客户端，便于结算已发生 token
            if (outputEmitted != null) {
                outputEmitted.set(true);
            }
            emitStepSnapshot(state, emitter, true);
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "OpenCode 执行失败: " + failure);
        }
        if (!finished[0]) {
            if (state.answer.isEmpty() && !state.emittedTextChunk) {
                if (outputEmitted != null) {
                    outputEmitted.set(true);
                }
                emitStepSnapshot(state, emitter, true);
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 执行超时");
            }
            log.warn("[opencode] stream ended without Z sessionNum={} chars={}",
                    sessionNum, state.answer.length());
        }
        // 对齐默认引擎 PostReasoning：同 id 的 isLast=true 终帧（前端会去重内容，只取 usage）
        String text = state.answer.toString().trim();
        emitStepSnapshot(state, emitter, true);
        return new TurnStream(text, state.messageId, state.agentName, state.usage, state.structured);
    }

    private void applyStreamLine(String line, StreamEmitState state, StringBuilder failure,
                                 HitlStreamContext hitl, FluxSink<AgentInvokeFrame> emitter,
                                 TimingCtx timing) {
        if (line.startsWith("M\t")) {
            if (timing != null) {
                timing.phase("turn:" + unquote(line.substring(2)));
            }
            return;
        }
        if (line.startsWith("T\t")) {
            String delta = unquote(line.substring(2));
            if (timing != null && !delta.isEmpty()) {
                timing.markFirstToken("text");
            }
            emitOpenCodeTextFrame(delta, state, emitter);
        } else if (line.startsWith("R\t")) {
            // 关闭思考时丢弃 reasoning.delta，与默认引擎「不输出 thinking」一致
            if (!state.thinkingOn) {
                return;
            }
            String delta = unquote(line.substring(2));
            if (!delta.isEmpty()) {
                if (timing != null) {
                    timing.markFirstToken("thinking");
                }
                appendStepText(state, delta, true);
                emitter.next(reasoningFrame(delta, false, state, true));
            }
        } else if (line.startsWith("U\t")) {
            state.usage = parseUsage(unquote(line.substring(2)));
        } else if (line.startsWith("Q\t")) {
            if (timing != null) {
                timing.markFirstToken("form");
            }
            handleFormCreated(line.substring(2), state, hitl, failure, emitter);
        } else if (line.startsWith("C\t")) {
            handleToolCallStart(line.substring(2), state, emitter);
        } else if (line.startsWith("X\t")) {
            handleToolResult(line.substring(2), state, emitter);
        } else if (line.startsWith("S\t")) {
            state.structured = parseStructured(line.substring(2));
        } else if (line.startsWith("F\t")) {
            failure.append(unquote(line.substring(2)));
        }
    }

    /**
     * OpenCode {@code form.created} → 平台 {@code user_input.*}，应答后回写沙箱内 form reply。
     */
    @SuppressWarnings("unchecked")
    private void handleFormCreated(String rawJson, StreamEmitState state, HitlStreamContext hitl,
                                   StringBuilder failure, FluxSink<AgentInvokeFrame> emitter) {
        try {
            Map<String, Object> payload = objectMapper.readValue(rawJson, Map.class);
            Map<String, Object> ocForm = payload;
            if (payload.get("form") instanceof Map<?, ?>) {
                ocForm = (Map<String, Object>) payload.get("form");
            }
            Map<String, Object> form = OpenCodeQuestionForms.toForm(ocForm);
            String formId = OpenCodeQuestionForms.formIdOf(form);
            String ocSessionId = OpenCodeQuestionForms.sessionIdOf(form);
            if (formId.isBlank()) {
                failure.append("OpenCode form 缺少 id");
                return;
            }
            if (!hitl.userInputOn) {
                replyOpenCodeForm(hitl, ocSessionId, formId, null, true);
                return;
            }
            String toolCallId = "oc-form-" + formId;
            ToolUseBlock toolCall = ToolUseBlock.builder()
                    .id(toolCallId)
                    .name(RequestUserInputTool.NAME)
                    .input(form)
                    .build();
            UserInputHitlService.Pending pending = userInputHitlService.register(
                    hitl.sessionNum, hitl.runId, state.messageId, toolCall, form);
            UserInputRequiredEvent required = UserInputRequiredEvent.builder()
                    .runId(hitl.runId)
                    .sessionId(hitl.sessionNum)
                    .replyId(state.messageId)
                    .requestId(pending.getRequestId())
                    .toolCallId(toolCallId)
                    .toolName(RequestUserInputTool.NAME)
                    .form(form)
                    .build();
            emitter.next(AgentInvokeFrame.userInputRequired(required));
            UserInputHitlService.Answer answer = userInputHitlService.awaitAnswer(pending.getRequestId())
                    .block(HITL_TIMEOUT);
            if (answer == null) {
                replyOpenCodeForm(hitl, ocSessionId, formId, null, true);
                failure.append("用户表单等待超时");
                return;
            }
            boolean cancel = "cancel".equals(answer.getAction());
            if (cancel) {
                replyOpenCodeForm(hitl, ocSessionId, formId, null, true);
            } else {
                Map<String, Object> ocAnswer = OpenCodeQuestionForms.toAnswer(form, answer.getValues());
                replyOpenCodeForm(hitl, ocSessionId, formId, ocAnswer, false);
            }
            emitter.next(AgentInvokeFrame.userInputAccepted(Map.of(
                    "runId", hitl.runId == null ? "" : hitl.runId,
                    "requestId", pending.getRequestId(),
                    "status", cancel ? "cancelled" : "submitted")));
        } catch (BusinessException ex) {
            failure.append(ex.getMessage() == null ? "HITL 失败" : ex.getMessage());
        } catch (Exception ex) {
            log.warn("[opencode] form hitl failed: {}", ex.toString());
            failure.append("OpenCode 人机协同失败: " + ex.getMessage());
        }
    }

    private void replyOpenCodeForm(HitlStreamContext hitl, String ocSessionId, String formId,
                                   Map<String, Object> answer, boolean cancel) throws Exception {
        String sid = ocSessionId == null ? "" : ocSessionId.trim();
        if (sid.isBlank()) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode form 缺少 sessionID");
        }
        String path = "/api/session/" + sid + "/form/" + formId + (cancel ? "" : "/reply");
        String method = cancel ? "DELETE" : "POST";
        String bodyJson = cancel ? "" : objectMapper.writeValueAsString(Map.of(
                "answer", answer == null ? Map.of() : answer));
        String cmd = "cd " + shellQuote(hitl.root) + " && python3 - <<'PY'\n"
                + "import json, urllib.request, base64\n"
                + "password = open('.agentops-server-password', encoding='utf-8').read().strip()\n"
                + "auth = base64.b64encode(('opencode:' + password).encode()).decode()\n"
                + "body = " + pythonRepr(bodyJson) + "\n"
                + "data = None if not body else body.encode()\n"
                + "req = urllib.request.Request(\n"
                + "    'http://127.0.0.1:4096" + path + "',\n"
                + "    data=data,\n"
                + "    method='" + method + "',\n"
                + "    headers={'Authorization': 'Basic ' + auth, 'Content-Type': 'application/json'},\n"
                + ")\n"
                + "urllib.request.urlopen(req, timeout=30).read()\n"
                + "PY\n";
        OpenSandboxCommandResult result = execBridge.exec(hitl.instanceId, hitl.sessionNum, hitl.env,
                sandboxProperties.getTtlMinutes(), cmd);
        if (result.exitCode() == null || result.exitCode() != 0) {
            String err = result.stderr() == null ? "" : result.stderr();
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "回写 OpenCode form 失败: " + err);
        }
    }

    /** 把 JSON 文本安全塞进 Python 字符串字面量。 */
    static String pythonRepr(String value) {
        if (value == null) {
            return "''";
        }
        return "'''" + value.replace("\\", "\\\\").replace("'''", "\\'\\'\\'") + "'''";
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b == null ? "" : b;
    }

    private record HitlStreamContext(String instanceId, String sessionNum, String runId,
                                     Map<String, String> env, String root, boolean userInputOn) {
    }

    /** 首轮耗时打点：elapsed 相对 invoke 起点。 */
    static final class TimingCtx {
        final long t0 = System.currentTimeMillis();
        final String sessionNum;
        final String runId;
        volatile boolean firstTokenLogged;

        TimingCtx(String sessionNum, String runId) {
            this.sessionNum = sessionNum;
            this.runId = runId;
        }

        void phase(String name) {
            log.info("[opencode][timing] sessionNum={} runId={} phase={} elapsedMs={}",
                    sessionNum, runId, name, System.currentTimeMillis() - t0);
        }

        void markFirstToken(String kind) {
            if (firstTokenLogged) {
                return;
            }
            firstTokenLogged = true;
            phase("first_token kind=" + kind);
        }
    }

    /**
     * OpenCode 一帧对应调试台一帧：不做二次拆字，节奏跟 {@code session.*.delta} 一致。
     */
    static void emitOpenCodeTextFrame(String delta, StreamEmitState state, FluxSink<AgentInvokeFrame> emitter) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        state.answer.append(delta);
        appendStepText(state, delta, false);
        emitter.next(reasoningFrame(delta, false, state, false));
        state.emittedTextChunk = true;
    }

    private static AgentInvokeFrame reasoningFrame(String piece, boolean last, StreamEmitState state,
                                                   boolean thinking) {
        Msg.Builder builder = Msg.builder()
                .id(state.messageId)
                .role(MsgRole.ASSISTANT)
                .content(List.of(thinking
                        ? ThinkingBlock.builder().thinking(piece).build()
                        : TextBlock.builder().text(piece).build()));
        builder.metadata(Map.of(ENGINE_META_KEY, ENGINE_OPENCODE));
        if (state.agentName != null && !state.agentName.isBlank()) {
            builder.name(state.agentName);
        }
        if (last && state.usage != null) {
            builder.usage(state.usage);
        }
        return AgentInvokeFrame.agent(new Event(EventType.REASONING, builder.build(), last));
    }

    /** 把 text/thinking 增量合并进当前 step 的有序块，避免产生大量碎片块。 */
    private static void appendStepText(StreamEmitState state, String delta, boolean thinking) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        List<ContentBlock> blocks = state.stepBlocks;
        if (!blocks.isEmpty()) {
            ContentBlock last = blocks.get(blocks.size() - 1);
            if (thinking && last instanceof ThinkingBlock tb) {
                blocks.set(blocks.size() - 1,
                        ThinkingBlock.builder().thinking(tb.getThinking() + delta).build());
                return;
            }
            if (!thinking && last instanceof TextBlock tx) {
                blocks.set(blocks.size() - 1,
                        TextBlock.builder().text(tx.getText() + delta).build());
                return;
            }
        }
        blocks.add(thinking
                ? ThinkingBlock.builder().thinking(delta).build()
                : TextBlock.builder().text(delta).build());
    }

    /**
     * 发出当前 step 的 isLast 聚合快照（与 AgentScope PostReasoning 同形）。
     * <p>调试台 {@code SegmentAccumulator} 只消费 isLast=true 帧，因此必须用聚合视图落库。
     */
    private static void emitStepSnapshot(StreamEmitState state, FluxSink<AgentInvokeFrame> emitter,
                                         boolean withUsage) {
        if (state.stepBlocks.isEmpty() && !(withUsage && state.usage != null)) {
            return;
        }
        Msg.Builder builder = Msg.builder()
                .id(state.messageId)
                .role(MsgRole.ASSISTANT)
                .content(new ArrayList<>(state.stepBlocks));
        builder.metadata(Map.of(ENGINE_META_KEY, ENGINE_OPENCODE));
        if (state.agentName != null && !state.agentName.isBlank()) {
            builder.name(state.agentName);
        }
        if (withUsage && state.usage != null) {
            builder.usage(state.usage);
        }
        emitter.next(AgentInvokeFrame.agent(new Event(EventType.REASONING, builder.build(), true)));
    }

    /**
     * 工具调用开始：先发增量 ToolUseBlock 供前端实时展示，再发 isLast 聚合快照，
     * 保证持久化在 tool_result 之前已持有 tool_use。
     */
    @SuppressWarnings("unchecked")
    private void handleToolCallStart(String raw, StreamEmitState state, FluxSink<AgentInvokeFrame> emitter) {
        Map<String, Object> payload = readMap(raw);
        String callId = str(payload.get("callID"));
        if (callId.isEmpty() || !state.toolSeen.add(callId)) {
            return;
        }
        String toolName = str(payload.get("tool"));
        Map<String, Object> input = payload.get("input") instanceof Map<?, ?>
                ? (Map<String, Object>) payload.get("input") : Map.of();
        ToolUseBlock block = ToolUseBlock.builder()
                .id(callId)
                .name(toolName.isEmpty() ? "tool" : toolName)
                .input(input)
                .build();
        state.stepBlocks.add(block);

        Msg.Builder live = Msg.builder()
                .id(state.messageId)
                .role(MsgRole.ASSISTANT)
                .content(List.<ContentBlock>of(block))
                .metadata(Map.of(ENGINE_META_KEY, ENGINE_OPENCODE));
        if (state.agentName != null && !state.agentName.isBlank()) {
            live.name(state.agentName);
        }
        emitter.next(AgentInvokeFrame.agent(new Event(EventType.REASONING, live.build(), false)));
    }

    /** 工具结果：按 callID 回填 ToolResultBlock（EventType.TOOL_RESULT）。 */
    private void handleToolResult(String raw, StreamEmitState state, FluxSink<AgentInvokeFrame> emitter) {
        Map<String, Object> payload = readMap(raw);
        String callId = str(payload.get("callID"));
        if (callId.isEmpty() || !state.toolResultSeen.add(callId)) {
            return;
        }
        String toolName = str(payload.get("tool"));
        String error = str(payload.get("error"));
        String status = str(payload.get("status"));
        boolean isError = !error.isEmpty()
                || "error".equalsIgnoreCase(status)
                || "cancelled".equalsIgnoreCase(status)
                || "canceled".equalsIgnoreCase(status);
        String outputText = outputToText(payload.get("output"));
        if (outputText.isEmpty() && isError) {
            outputText = error;
        }
        List<ContentBlock> output;
        if (outputText.isEmpty()) {
            output = List.of();
        } else {
            output = List.of(TextBlock.builder().text(outputText).build());
        }
        ToolResultBlock block = ToolResultBlock.builder()
                .id(callId)
                .name(toolName.isEmpty() ? "tool" : toolName)
                .output(output)
                .state(isError ? ToolResultState.ERROR : ToolResultState.SUCCESS)
                .build();
        String msgId = state.messageId;
        Msg msg = Msg.builder()
                .id(msgId)
                .role(MsgRole.TOOL)
                .content(List.<ContentBlock>of(block))
                .metadata(Map.of(ENGINE_META_KEY, ENGINE_OPENCODE))
                .build();
        emitter.next(AgentInvokeFrame.agent(new Event(EventType.TOOL_RESULT, msg, true)));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readMap(String raw) {
        try {
            return objectMapper.readValue(raw, Map.class);
        } catch (Exception ex) {
            return Map.of();
        }
    }

    private String outputToText(Object output) {
        if (output == null) {
            return "";
        }
        if (output instanceof String s) {
            return s;
        }
        try {
            return objectMapper.writeValueAsString(output);
        } catch (Exception ex) {
            return String.valueOf(output);
        }
    }

    static ChatUsage parseUsage(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            JsonNode node = new ObjectMapper().readTree(raw);
            int input = firstInt(node, 0, "inputTokens", "input_tokens", "input", "prompt_tokens");
            int output = firstInt(node, 0, "outputTokens", "output_tokens", "output", "completion_tokens");
            // 缓存命中：平台结构 cachedTokens / OpenCode 原生 cache.read / ACP 草稿 cachedReadTokens
            int cached = firstInt(node, -1, "cachedTokens", "cached_tokens",
                    "cachedReadTokens", "cached_read_tokens", "cache_read_input_tokens",
                    "cache.read", "cache_read", "prompt_tokens_details.cached_tokens");
            int total = firstInt(node, 0, "totalTokens", "total_tokens", "total");
            if (cached < 0) {
                cached = 0;
            }
            double time = node.path("time").asDouble(0);
            // 只有总量时反推输入，保证缓存命中率仍可计算
            if (input <= 0 && total > 0) {
                input = Math.max(0, total - output);
            }
            if (input <= 0 && output <= 0) {
                return null;
            }
            return ChatUsage.builder()
                    .inputTokens(input)
                    .outputTokens(output)
                    .cachedTokens(cached)
                    .time(time)
                    .build();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * 按字段路径顺序取第一个存在的整数；字段名为 JSON 路径，可含点号。
     *
     * @param node     用量对象
     * @param fallback 全部缺失时的兜底值
     * @param paths    候选字段路径
     * @return 首个数值字段；都不存在时返回兜底值
     */
    private static int firstInt(JsonNode node, int fallback, String... paths) {
        for (String path : paths) {
            JsonNode cur = node;
            for (String seg : path.split("\\.")) {
                if (cur == null || cur.isMissingNode()) {
                    cur = null;
                    break;
                }
                cur = cur.path(seg);
            }
            if (cur != null && cur.isNumber()) {
                return cur.asInt();
            }
        }
        return fallback;
    }

    /** 一轮 OpenCode 流式状态：稳定 messageId，对齐默认引擎 Event 协议。 */
    static final class StreamEmitState {
        final String messageId = UUID.randomUUID().toString();
        final String agentName;
        final boolean thinkingOn;
        final StringBuilder answer = new StringBuilder();
        /** 当前 step 的有序内容块（thinking / text / tool_use），用于 isLast 聚合快照。 */
        final List<ContentBlock> stepBlocks = new ArrayList<>();
        /** 已发出的工具调用/结果，避免 OpenCode 多次状态更新导致重复帧。 */
        final Set<String> toolSeen = new HashSet<>();
        final Set<String> toolResultSeen = new HashSet<>();
        boolean emittedTextChunk;
        ChatUsage usage;
        /** 原生结构化输出返回的已校验对象；未走原生 format 时为 null。 */
        Map<String, Object> structured;

        StreamEmitState(String agentName) {
            this(agentName, true);
        }

        StreamEmitState(String agentName, boolean thinkingOn) {
            this.agentName = agentName;
            this.thinkingOn = thinkingOn;
        }
    }

    record TurnStream(String text, String messageId, String agentName, ChatUsage usage,
                      Map<String, Object> structured) {
    }

    /**
     * ChatUsage → 结构化响应里的用模块。
     * <p>
     * 结构化路径此前不回填 usage，调用方（计费/统计）拿不到 token；与默认引擎对齐。
     *
     * @param usage 本轮用量，可空
     * @return 结构化响应用量；无用量返回 {@code null}
     */
    static StructuredInvokeVO.Usage toStructuredUsage(ChatUsage usage) {
        if (usage == null) {
            return null;
        }
        return StructuredInvokeVO.Usage.builder()
                .inputTokens(usage.getInputTokens())
                .outputTokens(usage.getOutputTokens())
                .totalTokens(usage.getTotalTokens())
                .build();
    }

    private static String unquote(String jsonString) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(jsonString, String.class);
        } catch (Exception ex) {
            return jsonString;
        }
    }

    private String ensureSandbox(String sessionNum, AgentDTO.ConfigSnapshot snapshot, Map<String, String> env,
                                 ModelCredential credential, TimingCtx timing) {
        RBucket<String> bucket = redissonClient.getBucket(SANDBOX_KEY + sessionNum);
        String existing = bucket.get();
        if (existing != null && sandboxContainerGateway.isAlive(existing)) {
            timing.phase("sandbox_reused id=" + existing);
            return existing;
        }
        // Agent 选定非默认规格时，通过 E2B create metadata 原地调整（ACS InplaceUpdate）；
        // 温池按固定规格保温，命中非默认规格时跳过温池，直接领取并原地改规格。
        TargetSpec target = resolveTargetSpec(snapshot);
        if (target == null) {
            // 优先取按模型预热好的池实例，首问可跳过 provider 冷启动。
            // 勿在此写 WARMED_KEY：池热 ≠ 本会话工作区已 prepared，否则 awaitPrefetch 会误放行。
            String pooled = poolWarmupService.tryAcquire(credential);
            if (pooled != null) {
                bucket.set(pooled, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
                timing.phase("sandbox_from_warm_pool id=" + pooled);
                return pooled;
            }
        }
        String chosenTemplate = target == null || StrUtil.isBlank(target.template())
                ? sandboxProperties.getOpencodeTemplate() : target.template();
        try {
            long t = System.currentTimeMillis();
            String created = sandboxContainerGateway.createWithTemplate(
                    target == null ? null : target.cpu(), target == null ? 0 : target.memoryMb(),
                    (int) sandboxProperties.getTtlMinutes(),
                    null, env, chosenTemplate);
            bucket.set(created, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            timing.phase("sandbox_created id=" + created + " costMs=" + (System.currentTimeMillis() - t)
                    + (target == null ? "" : " spec=" + target.cpu().toPlainString() + "C/" + target.memoryMb() + "MB")
                    + " template=" + chosenTemplate);
            return created;
        } catch (RuntimeException ex) {
            if (target != null && StrUtil.isBlank(target.template())) {
                log.warn("[opencode] create with spec={}C/{}MB failed, fallback default: {}",
                        target.cpu().toPlainString(), target.memoryMb(), ex.getMessage());
                return createDefaultSandbox(bucket, env);
            }
            log.warn("[opencode] create with template={} failed: {}", chosenTemplate, ex.getMessage());
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "会话工作目录不可用");
        }
    }

    /**
     * 强制换绑会话沙箱：旧实例失效时清理旧实例与绑定并重新创建；
     * 若并发请求已换绑到其他存活实例则直接复用。
     */
    private String rebindSandbox(String sessionNum, AgentDTO.ConfigSnapshot snapshot,
                                 Map<String, String> env, ModelCredential credential,
                                 TimingCtx timing, String staleInstanceId) {
        RBucket<String> bucket = redissonClient.getBucket(SANDBOX_KEY + sessionNum);
        String existing = bucket.get();
        if (existing != null && !existing.equals(staleInstanceId)
                && sandboxContainerGateway.isAlive(existing)) {
            timing.phase("sandbox_reused id=" + existing);
            return existing;
        }
        if (existing != null && existing.equals(staleInstanceId)) {
            try {
                sandboxContainerGateway.kill(existing);
            } catch (Exception ex) {
                log.warn("[opencode] kill stale sandbox failed id={}: {}", existing, ex.getMessage());
            }
            try {
                bucket.delete();
            } catch (Exception ex) {
                log.warn("[opencode] delete stale sandbox binding failed: {}", ex.getMessage());
            }
        }
        timing.phase("sandbox_rebind staleId=" + staleInstanceId);
        return ensureSandbox(sessionNum, snapshot, env, credential, timing);
    }

    private boolean isSandboxDead(String instanceId) {
        if (StrUtil.isBlank(instanceId)) {
            return false;
        }
        try {
            return !sandboxContainerGateway.isAlive(instanceId);
        } catch (Exception ex) {
            log.warn("[opencode] probe sandbox alive failed id={}: {}", instanceId, ex.getMessage());
            return false;
        }
    }

    /** 规格调整失败时的降级：按模板默认规格创建，保证会话可用。 */
    private String createDefaultSandbox(RBucket<String> bucket, Map<String, String> env) {
        try {
            String created = sandboxContainerGateway.createWithTemplate(
                    null, 0, (int) sandboxProperties.getTtlMinutes(),
                    null, env, sandboxProperties.getOpencodeTemplate());
            bucket.set(created, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            return created;
        } catch (RuntimeException ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "会话工作目录不可用");
        }
    }

    /**
     * 解析 Agent 绑定沙箱的规格；无绑定、未配置或等于模板默认（0.5C/1Gi）时返回 null。
     */
    private TargetSpec resolveTargetSpec(AgentDTO.ConfigSnapshot snapshot) {
        if (snapshot == null || StrUtil.isBlank(snapshot.getSandboxRef())) {
            return null;
        }
        try {
            SandboxDetailDTO detail = sandboxQueryService.getDetail(snapshot.getSandboxRef());
            if (detail == null || detail.getSandbox() == null) {
                return null;
            }
            BigDecimal cpu = detail.getSandbox().getCpu();
            Integer memoryMb = detail.getSandbox().getMemoryMb();
            if (cpu == null || memoryMb == null || memoryMb <= 0) {
                return null;
            }
            if (cpu.compareTo(new BigDecimal("0.5")) == 0 && memoryMb == 1024) {
                return null;
            }
            return new TargetSpec(cpu, memoryMb,
                    sandboxProperties.resolveSandboxTemplate(cpu, memoryMb, null));
        } catch (Exception ex) {
            log.warn("[opencode] resolve target spec failed ref={}: {}",
                    snapshot.getSandboxRef(), ex.getMessage());
            return null;
        }
    }

    /** 目标规格：CPU 核数 / 内存 MB / 规格模板（旧规格为空，走默认模板）。 */
    private record TargetSpec(BigDecimal cpu, int memoryMb, String template) {
    }

    /**
     * 准备会话工作区：静态资产打包一次写入；同实例同配置复用时只更新 prompt。
     * <p>
     * 原先 Skill / opencode.json / prompt / key / 脚本各自 {@code writeTextFile}，再单独起 serve，
     * 首问可达 8+ 次远程往返。这里收成「1 次写 bundle + 1 次 unpack&amp;serve」。
     */
    private void prepareWorkspace(String instanceId, String sessionNum, String root, String workspaceNum,
                                  AgentDTO.ConfigSnapshot snapshot, ModelCredential credential,
                                  String prompt, JsonNode schema, Map<String, String> env,
                                  TimingCtx timing) throws Exception {
        RLock lock = redissonClient.getLock(PREPARE_LOCK_KEY + sessionNum);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(PREPARE_LOCK_WAIT_SECONDS, PREPARE_LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
            if (!acquired) {
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 工作区准备繁忙，请重试");
            }
            prepareWorkspaceLocked(instanceId, sessionNum, root, workspaceNum, snapshot, credential,
                    prompt, schema, env, timing);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 工作区准备被中断");
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private void prepareWorkspaceLocked(String instanceId, String sessionNum, String root, String workspaceNum,
                                        AgentDTO.ConfigSnapshot snapshot, ModelCredential credential,
                                        String prompt, JsonNode schema, Map<String, String> env,
                                        TimingCtx timing) throws Exception {
        // 会话 env 与 FC 工具清单每轮重算：请求头映射 / 工具绑定变化后重写文件，
        // 由 serve 指纹判断是否重启，让内置 shell 与本地 MCP 及时看到新值
        Map<String, String> inbound = toolBridgeService.loadInboundHeaders(sessionNum);
        List<AgentTool> fcTools = toolBridgeService.buildBoundFunctionTools(snapshot, inbound, env);
        // 工具「有无」会影响 opencode.json 是否挂本地 MCP，纳入静态指纹，避免空↔非空切换后配置不重建
        String fingerprint = workspaceFingerprint(snapshot, credential, !fcTools.isEmpty());
        RBucket<String> prepared = redissonClient.getBucket(PREPARED_KEY + sessionNum);
        String marker = instanceId + "|" + fingerprint;
        // 锁内再读：并发方可能已落盘完成
        boolean reuseStatic = marker.equals(prepared.get());
        Map<String, String> files = new LinkedHashMap<>();
        files.put(".agentops-prompt.txt", prompt == null ? "" : prompt);
        files.put(SCHEMA_FILE, schema == null ? "" : schema.toString());
        files.put(ENV_FILE, HeaderEnvInjector.renderEnvFile(env));
        files.put(FC_TOOLS_FILE, fcToolsFileContent(fcTools));
        if (!reuseStatic) {
            files.putAll(buildStaticWorkspaceFiles(workspaceNum, snapshot, credential, sessionNum));
        }
        WorkspaceWrite written = applyWorkspaceFiles(
                instanceId, sessionNum, env, root, files, !reuseStatic, timing);
        // PID1 不能重启：serve 只留下 pending 指纹，reload 成功后才改名为已生效
        boolean configReloaded = acceptPid1Reload(instanceId, sessionNum, env, root, written.serveOut, timing);
        if (!reuseStatic) {
            if (!configReloaded) {
                configReloaded = reloadOpenCodeLocation(instanceId, sessionNum, env, root, timing);
            }
            if (!configReloaded) {
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 配置未重新加载");
            }
            // 进程先读到新 opencode.json，再建用户 session，避免预建会话停在旧工具列表
            ensureUserOcSession(instanceId, sessionNum, env, root, credential.modelId(), timing);
            prepared.set(marker, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            maybeWarmProvider(instanceId, sessionNum, env, root, credential, timing, configReloaded);
        } else if (written.runtimeChanged) {
            if (agentEngineProperties.isRestartOnRuntimeChange()) {
                String serveOut = ensureServeReady(instanceId, sessionNum, env, root, timing);
                acceptPid1Reload(instanceId, sessionNum, env, root, serveOut, timing);
            } else {
                timing.phase("serve_refresh skipped restart_disabled");
            }
        }
        timing.phase("workspace_prepared reuseStatic=" + reuseStatic + " files=" + files.size()
                + " runtimeChanged=" + written.runtimeChanged);
        log.info("[opencode] workspace prepared sessionNum={} instanceId={} reuseStatic={} files={} runtimeChanged={}",
                sessionNum, instanceId, reuseStatic, files.size(), written.runtimeChanged);
    }

    /**
     * 组装 Skill、opencode.json、密钥与固定脚本（不含每轮 prompt）。
     *
     * @return 相对 workspace root 的路径 → 内容
     */
    Map<String, String> buildStaticWorkspaceFiles(String workspaceNum, AgentDTO.ConfigSnapshot snapshot,
                                                  ModelCredential credential, String sessionNum)
            throws Exception {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(MODEL_KEY_FILE, credential.apiKey() == null ? "" : credential.apiKey());
        files.put(SERVER_PASSWORD_FILE, serverPassword());
        files.put(".agentops-turn.py", turnScript());
        files.put(".agentops-serve.sh", serveScript());
        files.put(".agentops-warmup.py", warmupScript());
        // Native 与 ACP 共用同一包装入口，共享 Skill 可统一 bash .agentops-exec.sh
        files.put(AcpWorkspaceLayout.EXEC_WRAPPER, acpScriptRepository.execWrapperScript());
        files.put(FC_MCP_SCRIPT, fcMcpScript());
        Map<String, String> inbound = toolBridgeService.loadInboundHeaders(sessionNum);
        files.putAll(buildSkillFiles(snapshot, workspaceNum));
        // 工具清单是每轮文件（见 prepareWorkspaceLocked）；这里只决定是否把本地 MCP 写进 opencode.json
        List<AgentTool> fcTools = toolBridgeService.buildBoundFunctionTools(snapshot, inbound);
        files.put("opencode.json", openCodeConfig(snapshot, credential, inbound, !fcTools.isEmpty()));
        return files;
    }

    /**
     * 优先 skillRefs 钉版本；否则 skillNums 当前版。
     */
    private Map<String, String> buildSkillFiles(AgentDTO.ConfigSnapshot snapshot, String workspaceNum) {
        Map<String, String> files = new LinkedHashMap<>();
        if (snapshot == null) {
            return files;
        }
        if (snapshot.getSkillRefs() != null && !snapshot.getSkillRefs().isEmpty()) {
            for (AgentDTO.ConfigSnapshot.SkillRef ref : snapshot.getSkillRefs()) {
                if (ref == null || StrUtil.isBlank(ref.getSkillNum()) || StrUtil.isBlank(ref.getVersionNum())) {
                    continue;
                }
                AgentSkill skill = agentScopeSkillRepositoryAdapter.getSkillByVersion(
                        ref.getSkillNum(), ref.getVersionNum());
                String body = skill == null ? "" : StrUtil.nullToEmpty(skill.getSkillContent());
                if (body.isBlank()) {
                    throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                            "Skill " + ref.getSkillNum() + "@" + ref.getVersionNum() + " 加载失败");
                }
                putSkillFiles(files, ref.getSkillNum(), body, skill);
            }
            return files;
        }
        List<String> skills = snapshot.getSkillNums() == null ? List.of() : snapshot.getSkillNums();
        for (String skillNum : skills) {
            if (skillNum == null || skillNum.isBlank()) {
                continue;
            }
            AgentSkill skill = agentScopeSkillRepositoryAdapter.getSkill(skillNum);
            String body = skill == null ? "" : StrUtil.nullToEmpty(skill.getSkillContent());
            if (body.isBlank()) {
                // 兼容旧路径：查询服务 detail
                var detail = skillQueryService.detail(skillNum, workspaceNum);
                body = detail == null || detail.getSkillMdContent() == null
                        ? "" : detail.getSkillMdContent();
            }
            if (body.isBlank()) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "Skill " + skillNum + " 加载失败");
            }
            putSkillFiles(files, skillNum, body, skill);
        }
        return files;
    }

    /**
     * 写入单个 Skill：SKILL.md 与其附件资源树（OpenCode 要求同目录下的相对路径文件可被引用）。
     *
     * @param files  工作区文件表
     * @param skillNum Skill 编号（作为 OpenCode skill 目录名）
     * @param body    SKILL.md 内容
     * @param skill   已装载的 AgentSkill（可空）
     */
    private void putSkillFiles(Map<String, String> files, String skillNum, String body, AgentSkill skill) {
        String base = SKILL_DIR + skillNum + "/";
        files.put(base + "SKILL.md", body);
        Map<String, String> resources = skill == null ? null : skill.getResources();
        if (resources == null || resources.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> entry : resources.entrySet()) {
            String path = entry.getKey();
            if (StrUtil.isBlank(path) || path.endsWith("/") || path.startsWith("/") || path.contains("..")) {
                continue;
            }
            files.put(base + path, toWorkspaceValue(entry.getValue()));
        }
    }

    /** 把 AgentScope 资源值转成工作区传输值：二进制加统一前缀，文本原样。 */
    private static String toWorkspaceValue(String value) {
        String content = StrUtil.nullToEmpty(value);
        if (content.startsWith(AGENT_RESOURCE_BASE64_PREFIX)) {
            return AcpWorkspaceLayout.BINARY_CONTENT_PREFIX
                    + content.substring(AGENT_RESOURCE_BASE64_PREFIX.length());
        }
        return content;
    }

    /**
     * 写 bundle JSON，再一次 exec 解包并拉起 serve。
     *
     * @param startServe 是否在解包后执行 {@code .agentops-serve.sh}
     * @return 运行时文件是否变化，以及本调用内 serve 脚本的标准输出
     */
    private WorkspaceWrite applyWorkspaceFiles(String instanceId, String sessionNum, Map<String, String> env,
                                        String root, Map<String, String> files, boolean startServe,
                                        TimingCtx timing) throws Exception {
        if (files == null || files.isEmpty()) {
            return new WorkspaceWrite(false, "");
        }
        // 仅每轮文件（prompt / schema / env / fc-tools）时走单文件写入，避免「写 bundle + unpack」两次往返；
        // 内容未变的文件跳过，减少无谓的远程写入
        if (files.keySet().stream().allMatch(PER_TURN_FILES::contains)) {
            Map<String, String> changed = changedFiles(instanceId, sessionNum, files);
            long tw = System.currentTimeMillis();
            for (Map.Entry<String, String> entry : changed.entrySet()) {
                execBridge.writeTextFile(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(),
                        root + "/" + entry.getKey(), entry.getValue());
            }
            rememberFileState(instanceId, sessionNum, changed);
            timing.phase("turn_files_write costMs=" + (System.currentTimeMillis() - tw)
                    + " files=" + changed.size() + "/" + files.size());
            boolean runtimeChanged = changed.containsKey(ENV_FILE) || changed.containsKey(FC_TOOLS_FILE);
            // reuseStatic 路径：仅运行时文件变化时才探测/重启 serve，否则完全跳过
            String serveOut = "";
            if (startServe) {
                serveOut = ensureServeReady(instanceId, sessionNum, env, root, timing);
            } else if (!runtimeChanged) {
                timing.phase("serve_ready skipped unchanged");
            }
            return new WorkspaceWrite(runtimeChanged, serveOut);
        }
        String bundleJson = objectMapper.writeValueAsString(files);
        long tw = System.currentTimeMillis();
        execBridge.writeTextFile(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(),
                root + "/" + BUNDLE_FILE, bundleJson);
        timing.phase("bundle_write costMs=" + (System.currentTimeMillis() - tw)
                + " bytes=" + bundleJson.length());
        String unpack = unpackBundleCommand(root, startServe);
        long tu = System.currentTimeMillis();
        Map<String, String> execEnv = startServe ? sandboxProperties.withLoongsuiteEnv(env) : env;
        OpenSandboxCommandResult applied = execBridge.exec(instanceId, sessionNum, execEnv,
                sandboxProperties.getTtlMinutes(), unpack);
        String serveOut = applied.stdout() == null ? "" : applied.stdout().trim();
        timing.phase("unpack" + (startServe ? "+serve" : "") + " costMs="
                + (System.currentTimeMillis() - tu)
                + (serveOut.isEmpty() ? "" : " out=" + compactServeOut(serveOut)));
        if (applied.exitCode() == null || applied.exitCode() != 0) {
            String err = applied.stderr() == null ? "" : applied.stderr();
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    startServe ? ("OpenCode 服务未就绪: " + err) : ("工作区写入失败: " + err));
        }
        rememberFileState(instanceId, sessionNum, files);
        if (!startServe) {
            serveOut = ensureServeReady(instanceId, sessionNum, env, root, timing);
        }
        return new WorkspaceWrite(true, serveOut);
    }

    /**
     * PID1 的 serve 不能杀掉。脚本打印 {@code SERVE_NEED_RELOAD} 时必须 reload 成功，
     * 再把 pending 指纹改成已生效；失败则本轮准备失败，下一轮指纹仍对不上，会再试。
     *
     * @return 本调用是否已经成功 reload
     */
    private boolean acceptPid1Reload(String instanceId, String sessionNum, Map<String, String> env,
                                     String root, String serveOut, TimingCtx timing) throws Exception {
        if (serveOut == null || !serveOut.contains("SERVE_NEED_RELOAD")) {
            return false;
        }
        if (!reloadOpenCodeLocation(instanceId, sessionNum, env, root, timing)) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 配置未重新加载");
        }
        commitServeFingerprint(instanceId, sessionNum, env, root, timing);
        return true;
    }

    /** reload 成功后把 serve 脚本写下的 pending 指纹改名为已生效。 */
    private void commitServeFingerprint(String instanceId, String sessionNum, Map<String, String> env,
                                        String root, TimingCtx timing) throws Exception {
        long ts = System.currentTimeMillis();
        OpenSandboxCommandResult committed = execBridge.exec(instanceId, sessionNum, env,
                sandboxProperties.getTtlMinutes(),
                "cd " + shellQuote(root) + " && mv -f .agentops-env.sha.pending .agentops-env.sha");
        timing.phase("serve_fp_commit costMs=" + (System.currentTimeMillis() - ts)
                + " exit=" + committed.exitCode());
        if (committed.exitCode() == null || committed.exitCode() != 0) {
            String err = committed.stderr() == null ? "" : committed.stderr();
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 配置指纹未提交: " + err);
        }
    }

    /**
     * 按内容 SHA-256 比较，筛出与上次落盘不一致的文件。
     *
     * @param files 待写文件
     * @return 内容变化的文件（保持原顺序）
     */
    private Map<String, String> changedFiles(String instanceId, String sessionNum, Map<String, String> files) {
        Map<String, String> state = loadFileState(instanceId, sessionNum);
        Map<String, String> changed = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : files.entrySet()) {
            String content = StrUtil.nullToEmpty(entry.getValue());
            if (!contentHash(content).equals(state.get(entry.getKey()))) {
                changed.put(entry.getKey(), content);
            }
        }
        return changed;
    }

    /** 记录已落盘文件的内容指纹，供下一轮跳过未变内容。 */
    private void rememberFileState(String instanceId, String sessionNum, Map<String, String> files) {
        if (instanceId == null || files == null || files.isEmpty()) {
            return;
        }
        try {
            Map<String, String> state = loadFileState(instanceId, sessionNum);
            files.forEach((name, content) -> state.put(name, contentHash(StrUtil.nullToEmpty(content))));
            redissonClient.getBucket(fileStateKey(instanceId, sessionNum))
                    .set(objectMapper.writeValueAsString(state),
                            Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
        } catch (Exception ex) {
            log.warn("[opencode] remember file state failed sessionNum={} instanceId={}: {}",
                    sessionNum, instanceId, ex.getMessage());
        }
    }

    /** 读取已落盘文件指纹；无记录或解析失败时返回空表（等价于全部需要重写）。 */
    private Map<String, String> loadFileState(String instanceId, String sessionNum) {
        if (instanceId == null) {
            return new LinkedHashMap<>();
        }
        try {
            RBucket<String> bucket = redissonClient.getBucket(fileStateKey(instanceId, sessionNum));
            String raw = bucket.get();
            if (StrUtil.isBlank(raw)) {
                return new LinkedHashMap<>();
            }
            @SuppressWarnings("unchecked")
            Map<String, String> map = objectMapper.readValue(raw, Map.class);
            return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        } catch (Exception ex) {
            log.warn("[opencode] load file state failed sessionNum={} instanceId={}: {}",
                    sessionNum, instanceId, ex.getMessage());
            return new LinkedHashMap<>();
        }
    }

    private static String fileStateKey(String instanceId, String sessionNum) {
        return FILE_STATE_KEY + instanceId + ":" + sessionNum;
    }

    private static String contentHash(String content) {
        return DigestUtil.sha256Hex(content);
    }

    /**
     * 把本轮 env 落盘为 JSON 与可 source 的 turn.sh，供 FC MCP 与 {@code .agentops-exec.sh} 读取。
     * <p>
     * 与 ACP 通道同格式。不写进 serve 进程环境，避免请求头变化触发的 serve 重启。
     */
    private void writeTurnEnvFile(String instanceId, String sessionNum, String root,
                                  Map<String, String> turnEnv, TimingCtx timing) throws Exception {
        long ts = System.currentTimeMillis();
        String json = objectMapper.writeValueAsString(turnEnv == null ? Map.of() : turnEnv);
        String turnSh = HeaderEnvInjector.renderEnvFile(turnEnv);
        // 本轮结束后该文件会被删除（避免密钥残留），故每轮必须重写，不能按内容指纹跳过
        execBridge.writeTextFile(instanceId, sessionNum, turnEnv, sandboxProperties.getTtlMinutes(),
                root + "/" + ENV_TURN_FILE, json);
        execBridge.writeTextFile(instanceId, sessionNum, turnEnv, sandboxProperties.getTtlMinutes(),
                root + "/" + AcpWorkspaceLayout.ENV_TURN_SH_FILE, turnSh == null ? "" : turnSh);
        if (timing != null) {
            timing.phase("turn_env_write costMs=" + (System.currentTimeMillis() - ts));
        }
    }

    /** @return serve 脚本标准输出，供识别 {@code SERVE_NEED_RELOAD} */
    private String ensureServeReady(String instanceId, String sessionNum, Map<String, String> env, String root,
                                  TimingCtx timing) throws Exception {
        long ts = System.currentTimeMillis();
        OpenSandboxCommandResult started = execBridge.exec(instanceId, sessionNum,
                sandboxProperties.withLoongsuiteEnv(env),
                sandboxProperties.getTtlMinutes(),
                "cd " + shellQuote(root)
                        + " && { chmod 600 .agentops-env 2>/dev/null || true; } && bash .agentops-serve.sh");
        String out = started.stdout() == null ? "" : started.stdout().trim();
        timing.phase("serve_ready costMs=" + (System.currentTimeMillis() - ts)
                + (out.isEmpty() ? "" : " out=" + compactServeOut(out)));
        if (started.exitCode() == null || started.exitCode() != 0) {
            String err = started.stderr() == null ? "" : started.stderr();
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(), "OpenCode 服务未就绪: " + err);
        }
        return out;
    }

    /**
     * 静态资产落盘后预建用户 OpenCode session，写入 {@code .agentops-oc-session}。
     * <p>
     * 不发 dummy prompt，避免与首问抢 provider；只把「建 session」从首问关键路径挪走。
     */
    private void ensureUserOcSession(String instanceId, String sessionNum, Map<String, String> env,
                                    String root, String modelId, TimingCtx timing) {
        long ts = System.currentTimeMillis();
        try {
            String cmd = "cd " + shellQuote(root)
                    + " && OC_MODEL_ID=" + shellQuote(modelId == null ? "" : modelId)
                    + " python3 - <<'PY'\n"
                    + "import json, urllib.request, base64, os\n"
                    + "root = os.getcwd()\n"
                    + "session_file = os.path.join(root, '.agentops-oc-session')\n"
                    + "if os.path.exists(session_file) and open(session_file, encoding='utf-8').read().strip():\n"
                    + "    print('OC_SESSION_EXISTS')\n"
                    + "    raise SystemExit(0)\n"
                    + "password = open(os.path.join(root, '.agentops-server-password'), encoding='utf-8').read().strip()\n"
                    + "auth = base64.b64encode(('opencode:' + password).encode()).decode()\n"
                    + "model_id = os.environ.get('OC_MODEL_ID') or ''\n"
                    + "body = json.dumps({'model': {'id': model_id, 'providerID': 'agentops'}}).encode()\n"
                    + "req = urllib.request.Request(\n"
                    + "    'http://127.0.0.1:4096/api/session',\n"
                    + "    data=body,\n"
                    + "    method='POST',\n"
                    + "    headers={'Authorization': 'Basic ' + auth, 'Content-Type': 'application/json'},\n"
                    + ")\n"
                    + "with urllib.request.urlopen(req, timeout=30) as resp:\n"
                    + "    created = json.loads(resp.read() or b'{}')\n"
                    + "session_id = (created.get('data') or created).get('id')\n"
                    + "if not session_id:\n"
                    + "    print('OC_SESSION_FAIL')\n"
                    + "    raise SystemExit(2)\n"
                    + "open(session_file, 'w', encoding='utf-8').write(session_id)\n"
                    + "print('OC_SESSION_CREATED', session_id)\n"
                    + "PY\n";
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), cmd);
            String out = result.stdout() == null ? "" : result.stdout().trim();
            boolean ok = result.exitCode() != null && result.exitCode() == 0;
            timing.phase("oc_session_prefetch " + (ok ? "ok" : "fail")
                    + " costMs=" + (System.currentTimeMillis() - ts)
                    + (out.isEmpty() ? "" : " out=" + compactServeOut(out)));
            if (!ok) {
                String err = result.stderr() == null ? "" : result.stderr();
                log.warn("[opencode] precreate oc session failed sessionNum={} err={}", sessionNum, err);
            }
        } catch (Exception ex) {
            timing.phase("oc_session_prefetch error costMs=" + (System.currentTimeMillis() - ts)
                    + " msg=" + ex.getMessage());
            log.warn("[opencode] precreate oc session error sessionNum={}: {}", sessionNum, ex.getMessage());
        }
    }

    /**
     * 真配置写入后：{@code /api/location/reload} + 按需 dummy {@code /prompt}。
     * <p>
     * 静态配置刚重写时，调用方应先 reload。{@code configReloaded} 为假时这里补一次，
     * 已预热实例只跳过 dummy，不再跳过 reload。reload 失败只记日志；PID1 由
     * {@link #acceptPid1Reload} 单独阻断。
     */
    private void maybeWarmProvider(String instanceId, String sessionNum, Map<String, String> env,
                                   String root, ModelCredential credential, TimingCtx timing,
                                   boolean configReloaded) {
        String modelId = credential == null ? "" : credential.modelId();
        RBucket<String> warmed = redissonClient.getBucket(WARMED_KEY + sessionNum);
        RBucket<String> invoking = redissonClient.getBucket(INVOKING_KEY + sessionNum);

        if (!configReloaded) {
            reloadOpenCodeLocation(instanceId, sessionNum, env, root, timing);
        }
        String existing = warmed.get();
        boolean instanceWarmed = instanceId != null && instanceId.equals(existing);
        boolean poolWarmed = poolWarmupService.isInstanceWarmed(instanceId, credential);
        if (instanceWarmed || poolWarmed) {
            if (poolWarmed) {
                warmed.set(instanceId, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
            }
            timing.phase(instanceWarmed
                    ? "provider_warmup skipped dummy already=" + instanceId
                    : "provider_warmup skipped dummy pool_warmed model=" + modelId);
            return;
        }
        if (invoking.get() != null) {
            timing.phase("provider_warmup skipped active_invoke");
            return;
        }
        try {
            Thread.sleep(WARMUP_QUIET_WINDOW_MS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            timing.phase("provider_warmup skipped interrupted");
            return;
        }
        if (invoking.get() != null) {
            timing.phase("provider_warmup skipped active_invoke");
            return;
        }
        long tw = System.currentTimeMillis();
        try {
            String cmd = "cd " + shellQuote(root)
                    + " && OC_MODEL_ID=" + shellQuote(modelId == null ? "" : modelId)
                    + " PYTHONUNBUFFERED=1 python3 -u .agentops-warmup.py";
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), cmd);
            String out = result.stdout() == null ? "" : result.stdout().trim();
            boolean ok = result.exitCode() != null && result.exitCode() == 0;
            timing.phase("provider_warmup " + (ok ? "ok" : "fail")
                    + " costMs=" + (System.currentTimeMillis() - tw)
                    + (out.isEmpty() ? "" : " out=" + compactServeOut(out)));
            if (ok) {
                warmed.set(instanceId, Duration.ofMinutes(sandboxProperties.getTtlMinutes()));
                poolWarmupService.markInstanceWarmed(instanceId, credential);
            } else {
                String err = result.stderr() == null ? "" : result.stderr();
                log.warn("[opencode] provider warmup failed sessionNum={} instanceId={} err={}",
                        sessionNum, instanceId, err);
            }
        } catch (Exception ex) {
            timing.phase("provider_warmup error costMs=" + (System.currentTimeMillis() - tw)
                    + " msg=" + ex.getMessage());
            log.warn("[opencode] provider warmup error sessionNum={} instanceId={}: {}",
                    sessionNum, instanceId, ex.getMessage());
        }
    }

    /**
     * 仅 reload 配置，不发 dummy prompt。
     *
     * @return HTTP 调用是否成功
     */
    private boolean reloadOpenCodeLocation(String instanceId, String sessionNum, Map<String, String> env,
                                        String root, TimingCtx timing) {
        long tr = System.currentTimeMillis();
        try {
            String cmd = "cd " + shellQuote(root) + " && python3 - <<'PY'\n"
                    + "import json, urllib.request, base64, os\n"
                    + "root = os.getcwd()\n"
                    + "password = open(os.path.join(root, '.agentops-server-password'), encoding='utf-8').read().strip()\n"
                    + "auth = base64.b64encode(('opencode:' + password).encode()).decode()\n"
                    + "req = urllib.request.Request(\n"
                    + "    'http://127.0.0.1:4096/api/location/reload',\n"
                    + "    data=b'{}',\n"
                    + "    method='POST',\n"
                    + "    headers={'Authorization': 'Basic ' + auth, 'Content-Type': 'application/json'},\n"
                    + ")\n"
                    + "with urllib.request.urlopen(req, timeout=30) as resp:\n"
                    + "    print('RELOAD', resp.status)\n"
                    + "PY\n";
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), cmd);
            String out = result.stdout() == null ? "" : result.stdout().trim();
            boolean ok = result.exitCode() != null && result.exitCode() == 0;
            timing.phase("config_reload " + (ok ? "ok" : "fail")
                    + " costMs=" + (System.currentTimeMillis() - tr)
                    + (out.isEmpty() ? "" : " out=" + compactServeOut(out)));
            if (!ok) {
                String err = result.stderr() == null ? "" : result.stderr();
                log.warn("[opencode] config reload failed sessionNum={} instanceId={} err={}",
                        sessionNum, instanceId, err);
            }
            return ok;
        } catch (Exception ex) {
            timing.phase("config_reload error costMs=" + (System.currentTimeMillis() - tr)
                    + " msg=" + ex.getMessage());
            log.warn("[opencode] config reload error sessionNum={} instanceId={}: {}",
                    sessionNum, instanceId, ex.getMessage());
            return false;
        }
    }

    /** 一次工作区落盘的结果。{@code serveOut} 仅在本调用执行过 serve 脚本时有内容。 */
    private static final class WorkspaceWrite {
        private final boolean runtimeChanged;
        private final String serveOut;

        private WorkspaceWrite(boolean runtimeChanged, String serveOut) {
            this.runtimeChanged = runtimeChanged;
            this.serveOut = serveOut == null ? "" : serveOut;
        }
    }

    private static String compactServeOut(String out) {
        return out.replace('\n', ' ').replaceAll("\\s+", " ").trim();
    }

    /**
     * 首问若抢在异步 prefetch 结束前到达，短暂等待工作区 {@code prepared}，优先命中热路径。
     * <p>
     * 仅以 {@code prepared} / {@code prefetching} 为准；勿用 {@code WARMED_KEY}
     *（温池领取或 provider 热状态 ≠ 静态资产已落盘）。
     */
    void awaitPrefetchWarmup(String sessionNum, TimingCtx timing) {
        RBucket<String> prepared = redissonClient.getBucket(PREPARED_KEY + sessionNum);
        if (prepared.get() != null && !prepared.get().isBlank()) {
            timing.phase("prefetch_wait skip already_prepared");
            return;
        }
        RBucket<String> prefetching = redissonClient.getBucket(PREFETCHING_KEY + sessionNum);
        if (prefetching.get() == null) {
            timing.phase("prefetch_wait skip idle");
            return;
        }
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < PREFETCH_WAIT_MAX_MS) {
            String prep = prepared.get();
            if (prep != null && !prep.isBlank()) {
                timing.phase("prefetch_wait prepared costMs=" + (System.currentTimeMillis() - start));
                return;
            }
            if (prefetching.get() == null) {
                timing.phase("prefetch_wait miss costMs=" + (System.currentTimeMillis() - start));
                return;
            }
            try {
                Thread.sleep(PREFETCH_WAIT_INTERVAL_MS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                timing.phase("prefetch_wait interrupted costMs=" + (System.currentTimeMillis() - start));
                return;
            }
        }
        timing.phase("prefetch_wait timeout costMs=" + (System.currentTimeMillis() - start));
    }

    /**
     * 在沙箱内把 {@link #BUNDLE_FILE} 拆成多文件；可选接着起 serve。
     *
     * @param root       工作区根
     * @param startServe 解包后是否起服务
     * @return shell 命令
     */
    static String unpackBundleCommand(String root, boolean startServe) {
        StringBuilder cmd = new StringBuilder();
        // && 必须跟在 <<'PY' 同一行；heredoc 结束符后再写 && 会触发 bash syntax error
        cmd.append("cd ").append(shellQuote(root)).append(" && python3 - <<'PY'");
        if (startServe) {
            cmd.append(" && bash .agentops-serve.sh");
        }
        cmd.append('\n');
        cmd.append(unpackBundlePython());
        cmd.append("PY\n");
        return cmd.toString();
    }

    /** 解包 bundle 的 Python 片段（供单测断言）。 */
    static String unpackBundlePython() {
        return """
                import base64, json, os
                root = os.getcwd()
                binary_prefix = chr(0) + "b64:"
                secret_files = {".agentops-env", ".agentops-env.turn", ".agentops-env.turn.sh", ".agentops-model-key", ".agentops-server-password"}
                with open(".agentops-bundle.json", encoding="utf-8") as f:
                    files = json.load(f)
                for rel, content in files.items():
                    path = os.path.join(root, rel)
                    parent = os.path.dirname(path)
                    if parent:
                        os.makedirs(parent, exist_ok=True)
                    if isinstance(content, str) and content.startswith(binary_prefix):
                        with open(path, "wb") as out:
                            out.write(base64.b64decode(content[len(binary_prefix):]))
                    else:
                        with open(path, "w", encoding="utf-8") as out:
                            out.write(content if content is not None else "")
                    # OSS 卷（ossfs2）不支持 chmod，失败不能阻断解包
                    try:
                        if rel in secret_files:
                            os.chmod(path, 0o600)
                        elif rel.endswith(".sh"):
                            os.chmod(path, 0o755)
                    except OSError:
                        pass
                os.remove(".agentops-bundle.json")
                """;
    }

    /**
     * 静态工作区指纹：配置 / 模型 / 脚本版本变了才重写 Skill 与脚本。
     *
     * @return 短指纹
     */
    static String workspaceFingerprint(AgentDTO.ConfigSnapshot snapshot, ModelCredential credential) {
        return workspaceFingerprint(snapshot, credential, false);
    }

    /**
     * 静态工作区指纹（含是否有 FC 工具）：配置 / 模型 / 脚本版本 / 工具存在性变化时重写静态资产。
     *
     * @param fcToolsPresent 当前是否绑定可执行的 FunctionCall 工具
     * @return 短指纹
     */
    static String workspaceFingerprint(AgentDTO.ConfigSnapshot snapshot, ModelCredential credential,
                                       boolean fcToolsPresent) {
        StringBuilder raw = new StringBuilder(WORKSPACE_SCRIPT_VERSION);
        raw.append('|').append(credential == null ? "" : nullToEmpty(credential.modelId()));
        raw.append('|').append(credential == null ? "" : nullToEmpty(credential.baseUrl()));
        raw.append('|').append(fcToolsPresent);
        if (snapshot != null) {
            raw.append('|').append(snapshot.getSkillNums());
            raw.append('|').append(snapshot.getSkillRefs());
            raw.append('|').append(snapshot.getToolNums());
            raw.append('|').append(snapshot.getToolRefs());
            raw.append('|').append(snapshot.getEnableUserFormInput());
            raw.append('|').append(snapshot.getEnableThinking());
            raw.append('|').append(snapshot.getTemperature());
            raw.append('|').append(snapshot.getOpenCodeContext());
            raw.append('|').append(nullToEmpty(snapshot.getSystemPrompt()));
            raw.append('|').append(snapshot.getHeaderEnvInjectEnabled());
            raw.append('|').append(snapshot.getHeaderEnvMappings());
        }
        return Integer.toHexString(raw.toString().hashCode());
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 组装 opencode.json：模型 + 远程 MCP 直连 + 可选 local FC MCP。
     * <p>
     * 服务写在 {@code mcp.servers} 下。本地 {@code command} 是可执行文件及其参数组成的数组。
     * {@code codemode: false} 让业务函数以 {@code agentops_fc_<原名>} 直接出现。
     */
    String openCodeConfig(AgentDTO.ConfigSnapshot snapshot, ModelCredential credential,
                          Map<String, String> inboundHeaders, boolean includeFcMcp) throws Exception {
        ObjectNode root = objectMapper.createObjectNode();
        String modelRef = modelRef(credential.modelId());
        root.put("model", modelRef);
        ObjectNode providers = objectMapper.createObjectNode();
        ObjectNode provider = objectMapper.createObjectNode();
        provider.put("name", "AgentOps");
        provider.putArray("env").add("AGENTOPS_MODEL_API_KEY");
        provider.put("package", "@opencode/ai/providers/openai-compatible");
        ObjectNode settings = objectMapper.createObjectNode();
        settings.put("baseURL", openAiCompatibleBase(credential.baseUrl()));
        settings.put("apiKey", "{file:" + MODEL_KEY_FILE + "}");
        provider.set("settings", settings);
        ObjectNode models = objectMapper.createObjectNode();
        ObjectNode model = objectMapper.createObjectNode();
        model.put("name", credential.modelId());
        model.put("modelID", credential.modelId());
        if (snapshot != null && snapshot.getTemperature() != null) {
            model.put("temperature", snapshot.getTemperature());
        }
        applyOpenCodeContextConfig(root, model, snapshot);
        models.set(credential.modelId(), model);
        provider.set("models", models);
        providers.set(PROVIDER_ID, provider);
        root.set("providers", providers);
        ObjectNode mcp = objectMapper.createObjectNode();
        ObjectNode servers = objectMapper.createObjectNode();
        for (AgentDTO.ConfigSnapshot.ToolRef ref : OpenCodeToolBridgeService.resolveToolRefs(snapshot)) {
            ToolDTO tool = toolQueryService.findByNum(ref.getToolNum());
            if (tool == null) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "工具 " + ref.getToolNum() + " 加载失败");
            }
            if (!OpenCodeToolBridgeService.isRemoteMcp(tool)) {
                continue;
            }
            ToolRunnerFactory.RemoteMcpEndpoint endpoint =
                    toolRunnerFactory.resolveRemoteMcpEndpoint(tool, inboundHeaders);
            if (endpoint == null || StrUtil.isBlank(endpoint.url())) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "工具 " + ref.getToolNum() + " 缺少远程 MCP url");
            }
            ObjectNode one = objectMapper.createObjectNode();
            one.put("type", "remote");
            one.put("codemode", false);
            one.put("url", endpoint.url());
            if (endpoint.headers() != null && !endpoint.headers().isEmpty()) {
                ObjectNode headers = objectMapper.createObjectNode();
                endpoint.headers().forEach(headers::put);
                one.set("headers", headers);
            }
            servers.set(ref.getToolNum(), one);
        }
        if (includeFcMcp) {
            ObjectNode local = objectMapper.createObjectNode();
            local.put("type", "local");
            // 关掉 Code Mode，业务函数按 agentops_fc_<原名> 直接暴露给模型。
            local.put("codemode", false);
            local.putArray("command").add("python3").add(FC_MCP_SCRIPT);
            servers.set(FC_MCP_NAME, local);
        }
        if (!servers.isEmpty()) {
            mcp.set("servers", servers);
        }
        root.set("mcp", mcp);
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    /**
     * 写入 OpenCode 上下文窗口与自动压缩触发点；未配置字段不写，保留 OpenCode 默认值。
     * <p>
     * OpenCode 有效输入窗口为 min(limit.input, limit.context)，自动压缩上限为
     * window - compaction.buffer，因此触发点换算为 buffer = window - trigger。
     */
    private void applyOpenCodeContextConfig(ObjectNode root, ObjectNode model, AgentDTO.ConfigSnapshot snapshot) {
        OpenCodeContextSetting config = snapshot == null ? null : snapshot.getOpenCodeContext();
        if (config == null) {
            return;
        }
        ObjectNode limit = objectMapper.createObjectNode();
        if (config.getContextTokens() != null) {
            limit.put("context", config.getContextTokens());
        }
        if (config.getInputTokens() != null) {
            limit.put("input", config.getInputTokens());
        }
        if (config.getOutputTokens() != null) {
            limit.put("output", config.getOutputTokens());
        }
        if (!limit.isEmpty()) {
            model.set("limit", limit);
        }
        if (config.getCompactionTriggerTokens() != null) {
            int window = OpenCodeContextConfig.effectiveInputWindowTokens(
                    config.getContextTokens(), config.getInputTokens());
            int trigger = config.getCompactionTriggerTokens();
            if (trigger <= 0 || trigger >= window) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "OpenCode 自动压缩触发点必须小于有效输入窗口 " + window + " tokens");
            }
            ObjectNode compaction = objectMapper.createObjectNode();
            compaction.put("auto", true);
            compaction.put("buffer", window - trigger);
            root.set("compaction", compaction);
        }
    }

    private void mergeRuntimeEnv(String sessionNum, AgentDTO.ConfigSnapshot snapshot, Map<String, String> env) {
        // 管理页沙箱静态 env 垫底；创建容器与 turn 文件共用。
        Map<String, String> withSandbox = sessionSandboxProvisioner.mergeWithSandboxEnv(snapshot, env);
        env.clear();
        env.putAll(withSandbox);
        // 会话号属于跨轮稳定项：同时进入沙箱创建环境 / .agentops-env / 每轮 exec，
        // 保证本地 FC MCP 子进程与 shell 工具都能拿到
        if (StrUtil.isNotBlank(sessionNum)) {
            env.put("AGENTOPS_SESSION_NUM", sessionNum);
        }
        Map<String, String> inbound = toolBridgeService.loadInboundHeaders(sessionNum);
        Map<String, String> fromHeaders = HeaderEnvInjector.resolve(snapshot, inbound);
        if (fromHeaders != null && !fromHeaders.isEmpty()) {
            env.putAll(fromHeaders);
        }
        putBridgeEnv(env);
    }

    private void putBridgeEnv(Map<String, String> env) {
        String base = agentEngineProperties.getBridgeBaseUrl();
        String token = agentEngineProperties.getBridgeToken();
        if (base != null && !base.isBlank()) {
            env.put("AGENTOPS_BRIDGE_BASE_URL", base.trim().replaceAll("/+$", ""));
        }
        if (token != null && !token.isBlank()) {
            env.put("AGENTOPS_BRIDGE_TOKEN", token.trim());
        }
        env.put("AGENTOPS_TOOL_TIMEOUT_SECONDS",
                String.valueOf(Math.max(30, agentEngineProperties.getToolTimeout().toSeconds())));
    }

    private List<Map<String, Object>> fcToolSchemas(List<AgentTool> tools) {
        List<Map<String, Object>> schemas = new ArrayList<>();
        for (AgentTool tool : tools) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", tool.getName());
            one.put("description", tool.getDescription() == null ? "" : tool.getDescription());
            one.put("parameters", tool.getParameters() == null ? Map.of() : tool.getParameters());
            schemas.add(one);
        }
        return schemas;
    }

    /**
     * 生成 {@link #FC_TOOLS_FILE} 内容：无工具时为空串（本地 MCP 不暴露任何函数）。
     *
     * @param tools 已绑定的 FC 工具
     * @return JSON 数组文本；空列表返回空串
     */
    String fcToolsFileContent(List<AgentTool> tools) throws Exception {
        if (tools == null || tools.isEmpty()) {
            return "";
        }
        return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(fcToolSchemas(tools));
    }

    /** 沙箱内 local MCP：list_tools / call_tool → agent-be 工具桥。 */
    static String fcMcpScript() {
        return """
                import json, os, sys, urllib.request

                env_turn_file = ".agentops-env.turn"
                tools_path = os.path.join(os.getcwd(), ".agentops-fc-tools.json")
                tools = json.load(open(tools_path, encoding="utf-8")) if os.path.exists(tools_path) else []

                def load_env():
                    # 每轮 env 由平台落盘：优先覆盖进程环境，保证 tools/call 拿到最新会话号/桥参数/请求头映射
                    env = dict(os.environ)
                    try:
                        with open(os.path.join(os.getcwd(), env_turn_file), encoding="utf-8") as handle:
                            overlay = json.load(handle)
                        if isinstance(overlay, dict):
                            for key, value in overlay.items():
                                env[str(key)] = "" if value is None else str(value)
                    except Exception:
                        pass
                    return env

                def reply(msg):
                    sys.stdout.write(json.dumps(msg, ensure_ascii=False) + "\\n")
                    sys.stdout.flush()

                def call_bridge(name, arguments):
                    env = load_env()
                    base = (env.get("AGENTOPS_BRIDGE_BASE_URL") or "").rstrip("/")
                    token = env.get("AGENTOPS_BRIDGE_TOKEN") or ""
                    session_num = env.get("AGENTOPS_SESSION_NUM") or ""
                    run_id = env.get("AGENTOPS_RUN_ID") or ""
                    try:
                        tool_timeout = int(env.get("AGENTOPS_TOOL_TIMEOUT_SECONDS") or 120)
                    except ValueError:
                        tool_timeout = 120
                    if not base or not token:
                        raise RuntimeError("AGENTOPS_BRIDGE_BASE_URL/TOKEN missing")
                    body = json.dumps({
                        "sessionNum": session_num,
                        "runId": run_id,
                        "toolName": name,
                        "arguments": arguments or {},
                    }).encode()
                    req = urllib.request.Request(
                        base + "/api/v1/internal/agent-engine/tool",
                        data=body,
                        method="POST",
                        headers={
                            "Content-Type": "application/json",
                            "X-Agent-Engine-Token": token,
                        },
                    )
                    with urllib.request.urlopen(req, timeout=tool_timeout) as resp:
                        payload = json.loads(resp.read().decode() or "{}")
                    data = payload.get("data") or {}
                    return data.get("content") or payload.get("message") or ""

                for raw in sys.stdin:
                    line = raw.strip()
                    if not line:
                        continue
                    try:
                        msg = json.loads(line)
                    except Exception:
                        continue
                    mid = msg.get("id")
                    method = msg.get("method")
                    if method == "initialize":
                        reply({"jsonrpc": "2.0", "id": mid, "result": {
                            "protocolVersion": "2024-11-05",
                            "capabilities": {"tools": {}},
                            "serverInfo": {"name": "agentops-fc", "version": "1.0.0"},
                        }})
                    elif method == "notifications/initialized":
                        continue
                    elif method == "tools/list":
                        listed = []
                        for t in tools:
                            listed.append({
                                "name": t.get("name"),
                                "description": t.get("description") or "",
                                "inputSchema": t.get("parameters") or {"type": "object", "properties": {}},
                            })
                        reply({"jsonrpc": "2.0", "id": mid, "result": {"tools": listed}})
                    elif method == "tools/call":
                        params = msg.get("params") or {}
                        name = params.get("name") or ""
                        arguments = params.get("arguments") or {}
                        try:
                            text = call_bridge(name, arguments)
                            reply({"jsonrpc": "2.0", "id": mid, "result": {
                                "content": [{"type": "text", "text": text}],
                            }})
                        except Exception as exc:
                            reply({"jsonrpc": "2.0", "id": mid, "result": {
                                "content": [{"type": "text", "text": "tool error: " + str(exc)}],
                                "isError": True,
                            }})
                    elif method == "ping":
                        reply({"jsonrpc": "2.0", "id": mid, "result": {}})
                    else:
                        if mid is not None:
                            reply({"jsonrpc": "2.0", "id": mid, "error": {
                                "code": -32601, "message": "Method not found: " + str(method),
                            }})
                """;
    }

    /**
     * 会话目录里若没有可认证的 OpenCode 服务，就拉起 {@code opencode serve}。
     * 密码从文件读取，不写进命令文本。
     *
     * @return shell 脚本
     */
    static String serveScript() {
        return """
                #!/bin/bash
                pass=$(cat .agentops-server-password)
                echo SERVE_BEGIN
                # 会话 env：先落 shell 初始化，供 agent 派生的登录/交互 shell 继承
                if [ -f .agentops-env ]; then
                  if mkdir -p /etc/profile.d 2>/dev/null && cp .agentops-env /etc/profile.d/agentops-env.sh 2>/dev/null; then
                    chmod 600 /etc/profile.d/agentops-env.sh 2>/dev/null || true
                    ENVSH=/etc/profile.d/agentops-env.sh
                  else
                    ENVSH="$PWD/.agentops-env"
                  fi
                  for f in "$HOME/.profile" "$HOME/.bashrc" "$HOME/.bash_profile"; do
                    [ -e "$f" ] || : > "$f" 2>/dev/null || continue
                    grep -q 'agentops-env' "$f" 2>/dev/null || { echo "" >> "$f"; echo "[ -f $ENVSH ] && . $ENVSH" >> "$f"; }
                  done
                fi
                # 指纹覆盖 env / FC 工具清单 / OpenCode 配置：任一变化都要让常驻进程重新加载
                fp=$( { cat .agentops-env .agentops-fc-tools.json opencode.json 2>/dev/null; } | sha256sum 2>/dev/null )
                prev=$( [ -f .agentops-env.sha ] && cat .agentops-env.sha 2>/dev/null )
                is_up() { curl -sf -m 1 -u "opencode:${pass}" http://127.0.0.1:4096/api/session?limit=1 >/dev/null 2>&1; }
                if is_up; then
                  if [ -n "$fp" ] && [ "$fp" = "$prev" ]; then
                    echo SERVE_REUSED
                    exit 0
                  fi
                  pid1=$(cat /proc/1/comm 2>/dev/null)
                  if [ "$pid1" = "opencode" ]; then
                    # 模板预启动的 serve 是 PID1，杀掉会终止沙箱。指纹先记 pending，平台 reload 成功后再改名。
                    echo SERVE_NEED_RELOAD
                    [ -n "$fp" ] && echo "$fp" > .agentops-env.sha.pending
                    exit 0
                  fi
                  echo SERVE_RESTART
                  if [ -f .opencode-serve.pid ]; then
                    kill "$(cat .opencode-serve.pid)" >/dev/null 2>&1 || true
                  fi
                  for i in 1 2 3 4 5 6 7 8 9 10; do is_up || break; sleep 0.2; done
                else
                  echo SERVE_SPAWN
                fi
                if [ -f .agentops-env ]; then set -a; . ./.agentops-env; set +a; fi
                OPENCODE_SERVER_PASSWORD="${pass}" nohup opencode serve --hostname 127.0.0.1 --port 4096 > .opencode-serve.log 2>&1 &
                echo $! > .opencode-serve.pid
                for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
                  if is_up; then
                    [ -n "$fp" ] && echo "$fp" > .agentops-env.sha
                    echo SERVE_READY attempt=$i
                    exit 0
                  fi
                  sleep 0.3
                done
                echo "OpenCode 服务未就绪" >&2
                exit 1
                """;
    }

    /**
     * 真配置落盘后的短预热：reload 配置，再在独立 session 上打一条 dummy prompt。
     * <p>
     * 不写入 {@code .agentops-oc-session}，避免污染用户会话。
     *
     * @return Python 脚本
     */
    static String warmupScript() {
        // WARMUP_PROMPT 内联进脚本；独立 OC session，不写用户 .agentops-oc-session
        return """
                import json, urllib.request, base64, os, sys, time
                root = os.getcwd()
                t0 = time.time()
                def mark(phase):
                    print("WARMUP", phase, "ms=" + str(int((time.time() - t0) * 1000)), flush=True)
                password = open(os.path.join(root, ".agentops-server-password"), encoding="utf-8").read().strip()
                model_id = os.environ.get("OC_MODEL_ID") or ""
                auth = base64.b64encode(("opencode:" + password).encode()).decode()

                def call(method, path, body=None, timeout=90):
                    data = None if body is None else json.dumps(body).encode()
                    request = urllib.request.Request(
                        "http://127.0.0.1:4096" + path,
                        data=data,
                        method=method,
                        headers={"Authorization": "Basic " + auth, "Content-Type": "application/json"},
                    )
                    with urllib.request.urlopen(request, timeout=timeout) as response:
                        raw = response.read()
                        return response.status, json.loads(raw) if raw else {}

                mark("start")
                try:
                    code, _ = call("POST", "/api/location/reload", {})
                    mark("reload status=" + str(code))
                except Exception as exc:
                    mark("reload_err " + str(exc))
                time.sleep(0.4)
                created = call("POST", "/api/session", {
                    "model": {"id": model_id, "providerID": "agentops"},
                })[1]
                session_id = (created.get("data") or created).get("id")
                if not session_id:
                    print("WARMUP fail no_session", flush=True)
                    sys.exit(2)
                mark("session " + session_id)
                try:
                    call("POST", "/api/session/" + session_id + "/prompt", {"text": "ok"}, timeout=90)
                    mark("prompt_done")
                except Exception as exc:
                    mark("prompt_err " + str(exc))
                    sys.exit(3)
                open(os.path.join(root, ".agentops-warmed"), "w", encoding="utf-8").write("1")
                mark("ok")
                """;
    }

    private String serverPassword() {
        String configured = sandboxProperties.getOpencodeServerPassword();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return "agentops-opencode";
    }

    /** 在沙箱里订阅 OpenCode SSE，每帧立刻打到 stdout（一行一帧，给 ACS execStreaming）。 */
    static String turnScript() {
        return """
                import json, urllib.request, urllib.error, base64, os, sys, threading, time
                root = os.getcwd()
                t0 = time.time()
                password = open(os.path.join(root, ".agentops-server-password"), encoding="utf-8").read().strip()
                prompt = open(os.path.join(root, ".agentops-prompt.txt"), encoding="utf-8").read()
                schema = None
                schema_path = os.path.join(root, ".agentops-schema.json")
                if os.path.exists(schema_path):
                    schema_raw = open(schema_path, encoding="utf-8").read().strip()
                    if schema_raw:
                        try:
                            schema = json.loads(schema_raw)
                        except Exception:
                            schema = None
                if schema is not None:
                    # 原生 format 不可用时的兜底：仍用 prompt 约束模型只输出 JSON
                    prompt = prompt + chr(10) + "只输出符合这个 JSON Schema 的对象，不要输出其它文字：" + chr(10) + json.dumps(schema, ensure_ascii=False)
                model_id = os.environ["OC_MODEL_ID"]
                user_input_on = os.environ.get("OC_USER_INPUT") == "on"
                auth = base64.b64encode(("opencode:" + password).encode()).decode()
                live = open(os.path.join(root, ".agentops-live.log"), "a", encoding="utf-8")

                def emit(line):
                    # 文件留底；stdout 给 ACS execStreaming —— OpenCode 一帧立刻出一帧
                    live.write(line + chr(10))
                    live.flush()
                    sys.stdout.write(line + chr(10))
                    sys.stdout.flush()

                def mark(phase):
                    emit("M\\t" + json.dumps({"phase": phase, "ms": int((time.time() - t0) * 1000)}))

                def call(method, path, body=None):
                    data = None if body is None else json.dumps(body).encode()
                    request = urllib.request.Request(
                        "http://127.0.0.1:4096" + path,
                        data=data,
                        method=method,
                        headers={"Authorization": "Basic " + auth, "Content-Type": "application/json"},
                    )
                    with urllib.request.urlopen(request, timeout=110) as response:
                        raw = response.read()
                        return json.loads(raw) if raw else {}

                def event_body(event):
                    props = event.get("properties")
                    if isinstance(props, dict):
                        return props
                    data = event.get("data")
                    return data if isinstance(data, dict) else {}

                mark("turn_script_start")
                session_file = os.path.join(root, ".agentops-oc-session")
                session_id = ""
                if os.path.exists(session_file):
                    session_id = open(session_file, encoding="utf-8").read().strip()
                if not session_id:
                    created = call("POST", "/api/session", {
                        "model": {"id": model_id, "providerID": "agentops"},
                    })
                    session_id = (created.get("data") or created).get("id")
                    if not session_id:
                        raise SystemExit("OpenCode 没有返回会话")
                    open(session_file, "w", encoding="utf-8").write(session_id)
                    mark("oc_session_created")
                else:
                    mark("oc_session_reused")
                seen_forms = set()
                seen_tool_starts = set()
                seen_tool_ends = set()
                tool_names = {}
                tool_inputs = {}
                first_delta_marked = False
                usage_by_message = {}
                usage_snapshot = None
                usage_last = None

                def usage_tuple(obj):
                    # OpenCode TokenUsage.Info：{input, output, reasoning, cache:{read,write}}
                    # 兼容平台 camelCase：{inputTokens, outputTokens, cachedTokens}
                    if not isinstance(obj, dict):
                        return None
                    inp = obj.get("inputTokens")
                    if inp is None:
                        inp = obj.get("input")
                    out = obj.get("outputTokens")
                    if out is None:
                        out = obj.get("output")
                    if inp is None and out is None:
                        return None
                    cached = obj.get("cachedTokens")
                    if cached is None and isinstance(obj.get("cache"), dict):
                        cached = obj.get("cache").get("read")
                    if cached is None:
                        cached = obj.get("cache_read")
                    try:
                        return (int(inp or 0), int(out or 0), int(cached or 0))
                    except (TypeError, ValueError):
                        return None

                def usage_find(obj, depth=0):
                    # 用量位置在不同版本不一致：顶层 / tokens / info / data / part，逐层兜底
                    if not isinstance(obj, dict) or depth > 4:
                        return None
                    direct = usage_tuple(obj)
                    if direct is not None:
                        return direct
                    for key in ("tokens", "usage", "info", "message", "data", "part"):
                        child = obj.get(key)
                        found = usage_find(child, depth + 1) if isinstance(child, dict) else None
                        if found is not None:
                            return found
                    return None

                def usage_message_id(obj, depth=0):
                    if not isinstance(obj, dict) or depth > 3:
                        return ""
                    for key in ("messageID", "messageId"):
                        val = obj.get(key)
                        if isinstance(val, str) and val:
                            return val
                    for key in ("info", "message", "part"):
                        child = obj.get(key)
                        if isinstance(child, dict):
                            mid = usage_message_id(child, depth + 1)
                            if mid:
                                return mid
                    val = obj.get("id")
                    return val if isinstance(val, str) and val.startswith("msg_") else ""

                def fetch_session_tokens():
                    try:
                        sess = call("GET", "/api/session/" + session_id)
                        info = sess.get("data") if isinstance(sess.get("data"), dict) else sess
                        return usage_tuple(info.get("tokens")) if isinstance(info, dict) else None
                    except Exception:
                        return None

                def usage_diff(end, base):
                    if end is None:
                        return None
                    if base is None:
                        return end
                    diff = (max(0, end[0] - base[0]), max(0, end[1] - base[1]),
                            max(0, end[2] - base[2]))
                    return diff if (diff[0] or diff[1] or diff[2]) else None

                def usage_total():
                    if usage_by_message:
                        summary = [0, 0, 0]
                        for item in usage_by_message.values():
                            summary[0] += item[0]
                            summary[1] += item[1]
                            summary[2] += item[2]
                        return tuple(summary)
                    if usage_snapshot is not None:
                        return usage_diff(usage_snapshot, usage_baseline) or usage_snapshot
                    return usage_last

                usage_sent = {"total": None}

                def emit_usage():
                    # 与默认引擎一致：用量一拿到就下发，执行中断也能保留已发生调用的 token；
                    # 重复值不重发，最终汇总由最后一条覆盖。
                    total = usage_total()
                    if total is None or not (total[0] or total[1] or total[2]):
                        return
                    if usage_sent["total"] == total:
                        return
                    usage_sent["total"] = total
                    emit("U" + chr(9) + json.dumps({
                        "inputTokens": total[0],
                        "outputTokens": total[1],
                        "cachedTokens": total[2],
                    }))

                def emit_final_usage():
                    emit_usage()

                # 本轮开始前的会话累计用量；结束时做差得到本轮 token（会话跨轮复用）
                usage_baseline = fetch_session_tokens()

                def emit_form(form_obj):
                    if not isinstance(form_obj, dict):
                        return
                    owner = form_obj.get("sessionID") or form_obj.get("sessionId")
                    if owner and owner != session_id:
                        return
                    fid = form_obj.get("id") or ""
                    if fid and fid in seen_forms:
                        return
                    if fid:
                        seen_forms.add(fid)
                    if not user_input_on:
                        if fid:
                            try:
                                call("DELETE", "/api/session/" + session_id + "/form/" + fid)
                            except Exception as exc:
                                emit("F\\t" + json.dumps("form cancel: " + str(exc)))
                        return
                    emit("Q\\t" + json.dumps(form_obj, ensure_ascii=False))

                def poll_forms():
                    try:
                        pending = call("GET", "/api/session/" + session_id + "/form")
                        for form_obj in (pending.get("data") or []):
                            emit_form(form_obj)
                    except Exception:
                        pass

                def flatten_content(content):
                    if isinstance(content, list):
                        parts = []
                        for b in content:
                            if isinstance(b, dict) and b.get("type") == "text":
                                parts.append(b.get("text") or "")
                        if parts:
                            return chr(10).join(parts)
                    return content

                # 先订阅事件，再发 prompt，避免错过 form.created
                event_req = urllib.request.Request(
                    "http://127.0.0.1:4096/api/event",
                    headers={"Authorization": "Basic " + auth},
                )
                native_cache = os.path.join(root, ".agentops-oc-native-format")

                def native_format_supported():
                    # 探测一次服务端是否支持 format: json_schema，结果按实例缓存
                    if os.path.exists(native_cache):
                        return open(native_cache, encoding="utf-8").read().strip() == "1"
                    supported = False
                    for path in ("/api/doc", "/doc", "/openapi.json"):
                        try:
                            probe = urllib.request.Request(
                                "http://127.0.0.1:4096" + path,
                                headers={"Authorization": "Basic " + auth},
                            )
                            with urllib.request.urlopen(probe, timeout=10) as response:
                                body = response.read().decode("utf-8", "ignore")
                            if "json_schema" in body:
                                supported = True
                                break
                        except Exception:
                            continue
                    try:
                        open(native_cache, "w", encoding="utf-8").write("1" if supported else "0")
                    except Exception:
                        pass
                    return supported

                def post_prompt(body):
                    request = urllib.request.Request(
                        "http://127.0.0.1:4096/api/session/" + session_id + "/prompt",
                        data=json.dumps(body).encode(),
                        method="POST",
                        headers={"Authorization": "Basic " + auth, "Content-Type": "application/json"},
                    )
                    # urlopen 返回即拿到响应头；先打点，再 drain body，避免冷启动时把首事件统计拖后
                    with urllib.request.urlopen(request, timeout=110) as response:
                        mark("prompt_sent")
                        raw = response.read()
                    return json.loads(raw) if raw else {}

                def structured_of(payload):
                    # 上游 {info:{structured}}；定制镜像可能再包一层 data
                    holders = [payload]
                    if isinstance(payload, dict) and isinstance(payload.get("data"), dict):
                        holders.append(payload.get("data"))
                    for holder in holders:
                        if not isinstance(holder, dict):
                            continue
                        info = holder.get("info") if isinstance(holder.get("info"), dict) else holder
                        if not isinstance(info, dict):
                            continue
                        err = info.get("error")
                        if isinstance(err, dict) and err.get("name") == "StructuredOutputError":
                            data = err.get("data") if isinstance(err.get("data"), dict) else {}
                            return None, (data.get("message") or "StructuredOutputError")
                        for key in ("structured", "structured_output"):
                            if info.get(key) is not None:
                                return info.get(key), None
                    return None, None

                def send():
                    try:
                        use_native = schema is not None and native_format_supported()
                        body = {"text": prompt}
                        if use_native:
                            body["format"] = {"type": "json_schema", "schema": schema, "retryCount": 2}
                            mark("native_format_on")
                        try:
                            payload = post_prompt(body)
                        except urllib.error.HTTPError as exc:
                            if not use_native:
                                raise
                            # 服务端不认 format：退回 prompt 约束，行为与旧版一致
                            mark("native_format_rejected status=" + str(exc.code))
                            payload = post_prompt({"text": prompt})
                        structured, err = structured_of(payload)
                        if err:
                            emit("F\\t" + json.dumps(err))
                        elif structured is not None:
                            emit("S\\t" + json.dumps(structured, ensure_ascii=False))
                    except Exception as exc:
                        emit("F\\t" + json.dumps(str(exc)))
                with urllib.request.urlopen(event_req, timeout=110) as stream:
                    mark("event_subscribed")
                    threading.Thread(target=send, daemon=True).start()
                    last_poll = time.time()
                    for raw in stream:
                        line = raw.decode().strip()
                        if not line.startswith("data:"):
                            continue
                        event = json.loads(line[5:].strip())
                        kind = event.get("type") or ""
                        data = event_body(event)
                        if kind == "server.heartbeat":
                            # 服务端心跳：长工具期间唯一的活动信号，转成平台活动帧
                            emit("H")
                            continue
                        if not first_delta_marked and kind in (
                            "session.text.delta", "message.part.updated", "session.reasoning.delta",
                            "form.created",
                        ):
                            first_delta_marked = True
                            mark("first_oc_event:" + kind)
                        owner = data.get("sessionID") or data.get("sessionId")
                        if not owner and isinstance(data.get("form"), dict):
                            owner = data.get("form", {}).get("sessionID") or data.get("form", {}).get("sessionId")
                        if owner and owner != session_id:
                            continue
                        if kind == "session.tool.input.started":
                            tid = data.get("id") or ""
                            if tid:
                                tool_names[tid] = data.get("name") or ""
                            continue
                        if kind == "session.tool.input.ended":
                            tid = data.get("id") or ""
                            if tid:
                                try:
                                    tool_inputs[tid] = json.loads(data.get("text") or "{}")
                                except Exception:
                                    tool_inputs[tid] = {}
                            continue
                        if kind == "session.tool.called":
                            tid = data.get("id") or ""
                            if tid:
                                if isinstance(data.get("input"), dict):
                                    tool_inputs[tid] = data.get("input")
                                if tid not in seen_tool_starts:
                                    seen_tool_starts.add(tid)
                                    emit("C" + chr(9) + json.dumps({
                                        "callID": tid, "tool": tool_names.get(tid) or "",
                                        "status": "running", "input": tool_inputs.get(tid),
                                        "output": None, "error": None, "time": None,
                                    }, ensure_ascii=False))
                            continue
                        if kind in ("session.tool.success", "session.tool.failed"):
                            tid = data.get("id") or ""
                            if tid and tid not in seen_tool_ends:
                                seen_tool_ends.add(tid)
                                if tid not in seen_tool_starts:
                                    seen_tool_starts.add(tid)
                                    emit("C" + chr(9) + json.dumps({
                                        "callID": tid, "tool": tool_names.get(tid) or "",
                                        "status": "running", "input": tool_inputs.get(tid),
                                        "output": None, "error": None, "time": None,
                                    }, ensure_ascii=False))
                                failed = kind == "session.tool.failed"
                                err = data.get("error") if failed else None
                                err_msg = ""
                                if isinstance(err, dict):
                                    err_msg = err.get("message") or err.get("type") or ""
                                output = None if failed else flatten_content(data.get("content"))
                                emit("X" + chr(9) + json.dumps({
                                    "callID": tid, "tool": tool_names.get(tid) or "",
                                    "status": "error" if failed else "completed",
                                    "input": tool_inputs.get(tid), "output": output, "error": err_msg,
                                    "time": data.get("time"),
                                }, ensure_ascii=False))
                            continue
                        if kind == "message.part.updated":
                            part = data.get("part") if isinstance(data.get("part"), dict) else data
                            if isinstance(part, dict) and part.get("type") == "tool":
                                st = part.get("state") if isinstance(part.get("state"), dict) else {}
                                call_id = part.get("callID") or part.get("id") or ""
                                tool_name = part.get("tool") or part.get("name") or ""
                                status = st.get("status") or ""
                                if call_id:
                                    payload = {
                                        "callID": call_id, "tool": tool_name, "status": status,
                                        "input": st.get("input"), "output": st.get("output"),
                                        "error": st.get("error"), "time": st.get("time"),
                                    }
                                    if call_id not in seen_tool_starts and (st.get("input") is not None or status in ("running", "completed", "error")):
                                        seen_tool_starts.add(call_id)
                                        emit("C" + chr(9) + json.dumps(payload, ensure_ascii=False))
                                    if status and status not in ("pending", "running") and call_id not in seen_tool_ends:
                                        seen_tool_ends.add(call_id)
                                        emit("X" + chr(9) + json.dumps(payload, ensure_ascii=False))
                                continue
                        if kind == "permission.asked":
                            pid = data.get("id") or data.get("requestID") or ""
                            if pid:
                                try:
                                    call("POST", "/api/session/" + session_id + "/permission/" + pid + "/reply",
                                         {"decision": "once"})
                                except Exception as exc:
                                    emit("F\\t" + json.dumps("permission: " + str(exc)))
                            continue
                        if kind == "form.created":
                            emit_form(data.get("form") if isinstance(data.get("form"), dict) else data)
                            continue
                        if kind == "question.asked":
                            emit("Q\\t" + json.dumps(data, ensure_ascii=False))
                            continue
                        if kind == "session.reasoning.delta" and os.environ.get("OC_THINKING") != "on":
                            continue
                        if kind in ("session.text.delta", "session.reasoning.delta"):
                            piece = data.get("text") or data.get("delta") or ""
                            if piece:
                                prefix = "T" if kind == "session.text.delta" else "R"
                                emit(prefix + "\\t" + json.dumps(piece))
                        if kind == "session.usage.recorded":
                            # 标题/压缩等辅助调用的用量不计入本轮
                            continue
                        found_usage = usage_find(data)
                        if found_usage is not None:
                            mid = usage_message_id(data)
                            if mid:
                                usage_by_message[mid] = found_usage
                            elif kind.startswith("session.usage."):
                                usage_snapshot = found_usage
                            else:
                                usage_last = found_usage
                            emit_usage()
                        if time.time() - last_poll >= 2.0:
                            poll_forms()
                            last_poll = time.time()
                        if kind in ("session.execution.succeeded", "session.execution.failed", "session.idle"):
                            if kind != "session.execution.succeeded":
                                emit("F\\t" + json.dumps(kind))
                            break
                emit_final_usage()
                emit("Z")
                """;
    }

    static String modelRef(String modelId) {
        return PROVIDER_ID + "/" + modelId;
    }

    /** OpenAI 兼容地址补上 {@code /v1}，已有则保持。 */
    static String openAiCompatibleBase(String baseUrl) {
        String trimmed = baseUrl == null ? "" : baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed;
        }
        return trimmed + "/v1";
    }

    private static String shellQuote(String value) {
        return "'" + (value == null ? "" : value.replace("'", "'\\''")) + "'";
    }

    static String buildPrompt(AgentDTO.ConfigSnapshot snapshot, NormalizedInvokeContent content,
                              boolean thinkingOn) {
        return buildPrompt(snapshot, content, thinkingOn, null);
    }

    /**
     * 构造本轮 prompt；系统提示词中的 {@code {{变量}}} 由平台先替换再下发。
     *
     * @param vars 会话/业务变量；空表示不替换（保持原文）
     */
    static String buildPrompt(AgentDTO.ConfigSnapshot snapshot, NormalizedInvokeContent content,
                              boolean thinkingOn, Map<String, String> vars) {
        String system = snapshot == null || snapshot.getSystemPrompt() == null ? "" : snapshot.getSystemPrompt();
        if (!system.isBlank() && vars != null && !vars.isEmpty()) {
            system = SysPromptVariableSubstitutor.substitute(system, vars);
        }
        String user = content.getText() == null ? "" : content.getText();
        StringBuilder prompt = new StringBuilder();
        if (!system.isBlank()) {
            prompt.append(system).append("\n\n");
        }
        if (!thinkingOn) {
            prompt.append("本次不要输出思考过程。\n");
        }
        prompt.append(user);
        return prompt.toString();
    }

    /** 原生结构化输出（{@code format: json_schema}）返回的已校验对象。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseStructured(String rawJson) {
        try {
            return objectMapper.readValue(rawJson, Map.class);
        } catch (Exception ex) {
            log.warn("[opencode] structured payload parse failed: {}", ex.toString());
            return null;
        }
    }

    private Map<String, Object> parseJson(String text) {
        Map<String, Object> json = parseJsonOrNull(text);
        if (json == null) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), StructuredOutputRules.SCHEMA_INVALID);
        }
        return json;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonOrNull(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return objectMapper.readValue(text.substring(start, end + 1), Map.class);
        } catch (Exception ex) {
            return null;
        }
    }
}
