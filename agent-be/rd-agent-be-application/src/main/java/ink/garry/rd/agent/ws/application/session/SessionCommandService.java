package ink.garry.rd.agent.ws.application.session;

import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeAgentEngine;
import ink.garry.rd.agent.ws.application.common.prompt.SysPromptVariableSubstitutor;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.session.dto.MessageDTO;
import ink.garry.rd.agent.ws.client.session.dto.SessionDTO;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AgentStatus;
import ink.garry.rd.agent.ws.domain.agent.valueobject.CreationMode;
import ink.garry.rd.agent.ws.domain.agent.valueobject.InputType;
import ink.garry.rd.agent.ws.domain.session.Message;
import ink.garry.rd.agent.ws.domain.session.Session;
import ink.garry.rd.agent.ws.domain.session.factory.SessionFactory;
import ink.garry.rd.agent.ws.domain.session.valueobject.AssistantSegment;
import ink.garry.rd.agent.ws.domain.session.valueobject.StepChain;
import ink.garry.rd.agent.ws.domain.session.valueobject.TurnTokenUsage;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.util.WorkspaceContext;
import ink.garry.rd.agent.ws.infra.common.util.WorkspaceContextHolder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Session 命令服务：负责会话创建 / 重命名 / 删除等写入用例编排。
 * <p>
 * <b>Agent 元数据访问约定</b>：本服务对 Agent 仅做只读校验（存在性 + 状态），通过
 * {@link AgentQueryService#findAgentByNum(String)} 拿到 {@link AgentDTO}；不再依赖
 * {@code AgentFactory} 与 {@code AgentVersionGateway}，避免越界装配重聚合根、
 * 也避免把 A2A / CONFIG 分支逻辑泄漏到会话用例。
 * <p>
 * <b>出参类型</b>：本 CommandService 返回 {@link SessionDTO}，Controller 出参的 VO 转换
 * 由 adapter 层 {@code SessionCommonAssembler} 负责。
 * <p>
 * <b>聚合装配</b>：Session / InvocationTrace 等聚合的 Repository / Gateway / Publisher
 * 装配统一由 {@link SessionFactory} 在 create / createByNum 时完成（v3.x 反转 §4.7），
 * 本服务不再持有 DomainEventPublisher 也不再写 wire helper。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SessionCommandService {

    /** A2A 模式下远端版本号缺失时的占位符（v2.6 PRD：A2A 不参与平台 Semver） */
    private static final String A2A_REMOTE_VERSION_PLACEHOLDER = "a2a-remote";

    /** 标题为空时的默认值 */
    private static final String DEFAULT_TITLE = "未命名会话";

    private final SessionFactory sessionFactory;
    private final AgentQueryService agentQueryService;
    private final SandboxPoolService sandboxPoolService;
    private final OpenCodeAgentEngine openCodeAgentEngine;
    private final ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannelResolver engineRunChannelResolver;
    private final ink.garry.rd.agent.ws.application.agentrunner.engine.AcpWarmupService acpWarmupService;

    /**
     * 创建会话：校验 Agent 状态后落库，不领取沙箱。
     * 容器在首次 exec / 写文件时由执行桥懒绑定。A2A / CONFIG 分支由 {@link #resolveSessionVersionNum} 内化。
     * <p>
     * 若 {@code title} 为空，则兜底为 {@value #DEFAULT_TITLE}。
     *
     * @param agentNum   绑定的 Agent 业务编号
     * @param skillHint  Skill 提示，可空
     * @param title      会话标题，可空（空时自动设为 {@value #DEFAULT_TITLE}）
     * @param operatorId 操作人 userId
     * @param origin     会话来源：DEBUG_CONSOLE / API
     * @return 新建会话 DTO
     */
    @Transactional
    public SessionDTO createSession(String agentNum, String skillHint, String title, String operatorId, String origin) {
        return createSession(agentNum, skillHint, title, operatorId, origin, null);
    }

    /**
     * 创建会话（可带默认调用上下文）。
     *
     * @param context 会话默认调用上下文，可空；写入前校验键/类型/大小
     */
    @Transactional
    public SessionDTO createSession(String agentNum, String skillHint, String title, String operatorId,
                                    String origin, Map<String, Object> context) {
        AgentDTO agent = agentQueryService.findAgentByNum(agentNum);
        if (!AgentStatus.PUBLISHED.name().equals(agent.getStatus())) {
            throw new BusinessException(BizCode.AGENT_OFFLINED.getCode(), "Agent 未发布或已下线");
        }
        if (StrUtil.isBlank(title)) {
            title = DEFAULT_TITLE;
        }
        SysPromptVariableSubstitutor.validateContext(context);
        String sessionVersionNum = resolveSessionVersionNum(agent);
        Session session = sessionFactory.createSession(
                agentNum, sessionVersionNum, skillHint, operatorId, title, origin,
                SysPromptVariableSubstitutor.toJson(context));
        session.save(operatorId);
        scheduleOpenCodePrefetch(agent, session.getNum(), operatorId);
        return toDTO(session);
    }

    /**
     * 预热归属的通道。
     * <p>
     * 预热是通道实现的一部分：HTTP 通道预起 serve，ACP 通道预起桥。两者不可混用，
     * 否则会在沙箱里拉起错误的运行时进程。
     *
     * @param agent 已装配的 Agent
     * @return 通道
     */
    private ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel resolvePrefetchChannel(AgentDTO agent) {
        AgentDTO.ConfigSnapshot snapshot = agent.getConfigSnapshot();
        var profile = ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile.fromNullable(
                snapshot.getEngineProfile(),
                ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.ACP);
        return engineRunChannelResolver.resolve(
                ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.ACP, profile,
                ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannelResolver.activeCapabilities(
                        ink.garry.rd.agent.ws.application.agent.StructuredOutputRules.enabled(
                                snapshot.getEnableStructuredOutput())));
    }

    /**
     * OpenCode 引擎：事务提交后异步预热沙箱 / serve / provider，尽量赶在用户首问前完成。
     */
    private void scheduleOpenCodePrefetch(AgentDTO agent, String sessionNum, String operatorId) {
        if (agent == null || agent.getConfigSnapshot() == null
                || ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.fromLegacy(
                        agent.getConfigSnapshot().getEngine())
                        != ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.ACP) {
            return;
        }
        // 预热绑定具体通道实现：HTTP 通道预起 serve，ACP 通道预起桥，不可混用
        ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel channel =
                resolvePrefetchChannel(agent);
        if (channel != ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.NATIVE_HTTP
                && channel != ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.ACP) {
            return;
        }
        WorkspaceContext workspaceContext = WorkspaceContextHolder.get();
        // session 创建路径原先未挂 Workspace 拦截器时 Holder 为空；用 Agent 归属空间兜底
        String workspaceNum = StrUtil.blankToDefault(
                WorkspaceContextHolder.currentWorkspaceNum(), agent.getWorkspaceNum());
        if (StrUtil.isBlank(workspaceNum)) {
            log.warn("[session] OpenCode prefetch skipped: workspaceNum empty sessionNum={}", sessionNum);
            return;
        }
        final String wsNum = workspaceNum;
        if (channel == ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.NATIVE_HTTP
                || channel == ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.ACP) {
            // 请求线程抓取入站头：Native 供 prefetch/工具桥；ACP 作防御性预写，每轮 run 仍覆盖
            openCodeAgentEngine.rememberInboundHeaders(sessionNum, agent.getConfigSnapshot());
        }
        if (channel == ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.NATIVE_HTTP) {
            // 同步打 prefetching 标，避免 afterCommit 前立刻 invoke 误判 idle 抢跑
            openCodeAgentEngine.markPrefetching(sessionNum);
        }
        Runnable job = () -> {
            try {
                if (workspaceContext != null) {
                    WorkspaceContextHolder.set(workspaceContext);
                } else {
                    WorkspaceContextHolder.set(WorkspaceContext.builder()
                            .workspaceNum(wsNum)
                            .member(true)
                            .build());
                }
                if (channel == ink.garry.rd.agent.ws.application.agentrunner.engine.EngineRunChannel.ACP) {
                    acpWarmupService.warmup(agent, sessionNum, operatorId, wsNum);
                } else {
                    openCodeAgentEngine.prefetchWarmup(agent, sessionNum, operatorId, wsNum);
                }
            } catch (Exception ex) {
                log.warn("[session] OpenCode prefetch failed sessionNum={}: {}", sessionNum, ex.getMessage());
            } finally {
                WorkspaceContextHolder.clear();
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    Mono.fromRunnable(job).subscribeOn(Schedulers.boundedElastic()).subscribe();
                }
            });
        } else {
            Mono.fromRunnable(job).subscribeOn(Schedulers.boundedElastic()).subscribe();
        }
    }

    /**
     * 浅合并本轮 context 到会话默认调用上下文并持久化。
     * {@code patch} 为空则跳过。
     *
     * @return 合并后的会话默认上下文（不可变视图语义：新建 Map）
     */
    @Transactional
    public Map<String, Object> mergeInvokeContext(String sessionNum, Map<String, Object> patch, String operatorId) {
        if (patch == null || patch.isEmpty()) {
            Session session = requireSession(sessionNum);
            return new java.util.LinkedHashMap<>(
                    SysPromptVariableSubstitutor.parseJson(session.getInvokeContextJson()));
        }
        SysPromptVariableSubstitutor.validateContext(patch);
        Session session = requireSession(sessionNum);
        Map<String, Object> merged = SysPromptVariableSubstitutor.shallowMergeObjects(
                SysPromptVariableSubstitutor.parseJson(session.getInvokeContextJson()), patch);
        SysPromptVariableSubstitutor.validateContext(merged);
        session.updateInvokeContext(SysPromptVariableSubstitutor.toJson(merged), operatorId);
        return merged;
    }

    /**
     * 读取会话默认调用上下文（只读，不校验归属）。
     */
    public Map<String, Object> getInvokeContext(String sessionNum) {
        Session session = requireSession(sessionNum);
        Map<String, Object> ctx = SysPromptVariableSubstitutor.parseJson(session.getInvokeContextJson());
        return ctx.isEmpty() ? Collections.emptyMap() : new java.util.LinkedHashMap<>(ctx);
    }

    /**
     * 按编号加载会话 DTO（只读，不校验归属）。
     */
    public SessionDTO getSession(String sessionNum) {
        return toDTO(requireSession(sessionNum));
    }

    /**
     * 重命名会话。
     *
     * @param sessionNum 会话业务编号
     * @param newTitle   新标题
     * @param operatorId 操作人 userId
     */
    @Transactional
    public void rename(String sessionNum, String newTitle, String operatorId) {
        Session session = requireSession(sessionNum);
        session.rename(newTitle, operatorId);
    }

    /**
     * 删除会话（级联删消息 / trace）。
     *
     * @param sessionNum 会话业务编号
     * @param operatorId 操作人 userId
     */
    @Transactional
    public void delete(String sessionNum, String operatorId) {
        Session session = requireSession(sessionNum);
        session.delete(operatorId);
        // 解绑会话沙箱容器（开池回 IDLE / 关池 kill）
        try {
            sandboxPoolService.releaseBySession(sessionNum, operatorId);
        } catch (Exception e) {
            // 不阻断会话删除；TTL 调度会兜底回收
            log.warn("[session-delete] release sandbox failed sessionNum={}: {}",
                    sessionNum, e.getMessage());
        }
    }

    /**
     * 追加一条用户消息，并刷新会话 lastMessageAt。
     * <p>
     * 仅会话归属人（operatorId == creatorUserId）可调用，权限由聚合根
     * {@link Session#appendUserMessage} 内置校验。
     *
     * @param sessionNum 会话业务编号
     * @param content    消息正文
     * @param inputType  输入类型（TEXT / IMAGE / VOICE 等）
     * @param traceId    本轮 invoke 的 traceId，可空
     * @param operatorId 操作人 userId，必须等于 creatorUserId
     * @return 新追加的消息 DTO
     */
    @Transactional
    public MessageDTO appendUserMessage(String sessionNum, String content, InputType inputType,
                                        String traceId, String operatorId) {
        return appendUserMessage(sessionNum, content, inputType, traceId, null, operatorId);
    }

    /**
     * 追加用户消息，并记下本轮 Run 编号。
     *
     * @param runId 本轮 Agent run 编号，可空
     */
    @Transactional
    public MessageDTO appendUserMessage(String sessionNum, String content, InputType inputType,
                                        String traceId, String runId, String operatorId) {
        Session session = requireSession(sessionNum);
        Message message = session.appendUserMessage(content, inputType, traceId, runId, operatorId);
        return toMessageDTO(message);
    }

    /**
     * 追加一条助手（ASSISTANT）消息，可携带思维链；不做归属人校验（系统侧调用）。
     *
     * @param sessionNum 会话业务编号
     * @param content    助手回复内容
     * @param stepChain  Agent 内部思维链，可空
     * @param traceId    本轮 invoke 的 traceId
     * @param operatorId 操作人 userId（通常为系统侧或调用人）
     * @return 新追加的消息 DTO
     */
    @Transactional
    public MessageDTO appendAssistantMessage(String sessionNum, String content, StepChain stepChain,
                                             String traceId, String operatorId) {
        return appendAssistantMessage(sessionNum, content, stepChain, null, null, traceId, operatorId);
    }

    /**
     * 追加一条助手（ASSISTANT）消息,可携带段列表 + 原始 ContentBlock JSON,
     * 用于历史消息完整渲染。不做归属人校验（系统侧调用）。
     *
     * @param sessionNum         会话业务编号
     * @param content            助手回复内容(所有 text 段拼接,旧字段兼容)
     * @param stepChain          思维链节点序列,典型由 SegmentAccumulator.toStepChain() 派生
     * @param segments           按到达顺序的段列表(thinking/text/tool_use);FE 历史路径直接渲染
     * @param contentBlocksJson  AgentScope Msg.content 原始 ContentBlock 列表 JSON,trace 导出兜底
     * @param traceId            本轮 invoke 的 traceId
     * @param operatorId         操作人 userId
     * @return 新追加的消息 DTO
     */
    @Transactional
    public MessageDTO appendAssistantMessage(String sessionNum, String content, StepChain stepChain,
                                             List<AssistantSegment> segments,
                                             String contentBlocksJson,
                                             String traceId, String operatorId) {
        return appendAssistantMessage(sessionNum, content, stepChain, segments, contentBlocksJson,
                traceId, null, null, operatorId);
    }

    /**
     * 追加助手消息，并记下本轮 Run 编号与汇总 Token。
     *
     * @param runId          本轮 Agent run 编号，可空
     * @param turnTokenUsage 本轮汇总用量；模型没回用量时为空
     */
    @Transactional
    public MessageDTO appendAssistantMessage(String sessionNum, String content, StepChain stepChain,
                                             List<AssistantSegment> segments,
                                             String contentBlocksJson,
                                             String traceId, String runId,
                                             TurnTokenUsage turnTokenUsage, String operatorId) {
        Session session = requireSession(sessionNum);
        Message message = session.appendAssistantMessage(
                content, stepChain, segments, contentBlocksJson, traceId, runId, turnTokenUsage, operatorId);
        return toMessageDTO(message);
    }

    private Session requireSession(String sessionNum) {
        Session session = sessionFactory.createByNum(sessionNum);
        if (session == null) {
            throw new BusinessException(BizCode.NOT_FOUND.getCode(), "会话不存在");
        }
        return session;
    }

    /**
     * 根据 Agent 元数据派生本次会话所绑定的版本号。
     * <p>
     * A2A 模式：取远端 Agent Card.version；缺失时使用占位符 {@value #A2A_REMOTE_VERSION_PLACEHOLDER}。<br>
     * CONFIG 模式：取 {@code agent.currentVersionNum}；按现行规则缺失不抛异常，原样透传。
     */
    private String resolveSessionVersionNum(AgentDTO agent) {
        if (CreationMode.A2A.name().equals(agent.getCreationMode())) {
            AgentDTO.A2aSource src = agent.getA2aSource();
            return src != null && StrUtil.isNotBlank(src.getRemoteVersion())
                    ? src.getRemoteVersion()
                    : A2A_REMOTE_VERSION_PLACEHOLDER;
        }
        return agent.getCurrentVersionNum();
    }

    /** Session 聚合 → SessionDTO 字段拷贝（仅 application 层内部使用）。 */
    private SessionDTO toDTO(Session session) {
        Map<String, Object> invokeContext = SysPromptVariableSubstitutor.parseJson(session.getInvokeContextJson());
        return SessionDTO.builder()
                .id(session.getId())
                .num(session.getNum())
                .agentNum(session.getAgentNum())
                .agentVersionNum(session.getAgentVersionNum())
                .skillHint(session.getSkillHint())
                .creatorUserId(session.getCreatorUserId())
                .title(session.getTitle())
                .lastMessageAt(session.getLastMessageAt())
                .origin(session.getOrigin())
                .invokeContext(invokeContext.isEmpty() ? null : new java.util.LinkedHashMap<>(invokeContext))
                .createNo(session.getCreateNo())
                .updateNo(session.getUpdateNo())
                .createTime(session.getCreateTime())
                .updateTime(session.getUpdateTime())
                .build();
    }

    /**
     * Message 聚合 → MessageDTO 字段拷贝；枚举以 {@code name()} 落 String，
     * stepChain 用 fastjson 序列化为 JSON 串原样透传。
     */
    private MessageDTO toMessageDTO(Message message) {
        return MessageDTO.builder()
                .id(message.getId())
                .num(message.getNum())
                .sessionNum(message.getSessionNum())
                .role(message.getRole() == null ? null : message.getRole().name())
                .inputType(message.getInputType() == null ? null : message.getInputType().name())
                .content(message.getContent())
                .stepChainJson(message.getStepChain() == null ? null : JSON.toJSONString(message.getStepChain()))
                .traceId(message.getTraceId())
                .runId(message.getRunId())
                .inputTokens(message.getTurnTokenUsage() == null ? null : message.getTurnTokenUsage().getInputTokens())
                .outputTokens(message.getTurnTokenUsage() == null ? null : message.getTurnTokenUsage().getOutputTokens())
                .cachedTokens(message.getTurnTokenUsage() == null ? null : message.getTurnTokenUsage().getCachedTokens())
                .totalTokens(message.getTurnTokenUsage() == null ? null : message.getTurnTokenUsage().getTotalTokens())
                .createNo(message.getCreateNo())
                .updateNo(message.getUpdateNo())
                .createTime(message.getCreateTime())
                .updateTime(message.getUpdateTime())
                .build();
    }
}
