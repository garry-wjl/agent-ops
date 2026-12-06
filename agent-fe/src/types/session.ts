/**
 * 调试台 / 会话领域类型 — 对齐 rd-agent-be SessionController 实际响应（v2.4）
 */

import type { AttachmentRef } from './attachment';
import type { PendingUserInput } from './userInput';

export type { PendingUserInput } from './userInput';
export type {
  UserInputFieldDef,
  UserInputFieldOption,
  UserInputFieldType,
  UserInputRespondAction,
  UserInputRespondParam,
} from './userInput';

export type MessageRole = 'USER' | 'ASSISTANT' | 'TOOL';
export type InputType = 'TEXT' | 'JSON' | 'MULTIMODAL';
export type InvocationStatus = 'SUCCESS' | 'FAILED' | 'TRUNCATED';

export interface StepNodeVO {
  stepId: string;
  skillName: string;
  input?: unknown;
  output?: unknown;
  status: 'success' | 'pending' | 'error';
  latencyMs?: number;
  error?: string | null;
  startedAt?: string;
  truncated?: boolean;
}

export interface StepChainVO {
  steps: StepNodeVO[];
}

/**
 * 单条消息。
 * - {@link content} 在 BE 是 {@code Object}：TEXT 模式为 string，JSON 模式为 object；
 *   前端展示侧需做兼容（统一 stringify 后 render）。
 * - BE 不返回 sessionNum（messages 已按 sessionNum 拉取，无需冗余）。
 */
export interface MessageVO {
  num: string;
  role: MessageRole;
  inputType?: InputType | null;
  content: string | Record<string, any>;
  stepChain?: StepChainVO | null;
  /**
   * 助手消息按到达顺序的段列表（thinking / text / tool_use）。
   * BE v3.x 新协议:历史消息也带 segments,FE 与本轮流式共用 AssistantSegmentList 渲染路径。
   * 旧消息或非 assistant 消息为 null/undefined,FE 自动降级到 content + stepChain。
   */
  segments?: AssistantSegment[] | null;
  traceId?: string;
  /** 本轮 Agent run 编号。历史消息为空。 */
  runId?: string | null;
  /** 本轮输入 token。只出现在助手消息上；历史消息或模型没回用量时为空。 */
  inputTokens?: number | null;
  /** 本轮输出 token。 */
  outputTokens?: number | null;
  /** 本轮缓存 token。 */
  cachedTokens?: number | null;
  /** 本轮总 token，等于输入加输出。 */
  totalTokens?: number | null;
  createTime: string;
}

/**
 * 会话中的一轮运行。没有 Run ID 的历史消息不会出现在这里。
 */
export interface SessionTurnVO {
  runId: string;
  userMessageNum?: string | null;
  assistantMessageNum?: string | null;
  inputTokens?: number | null;
  outputTokens?: number | null;
  cachedTokens?: number | null;
  totalTokens?: number | null;
}

/** 会话创建/重命名等接口的完整 VO */
export interface SessionVO {
  num: string;
  agentNum: string;
  agentVersionNum: string;
  skillHint?: string | null;
  title?: string;
  lastMessageAt?: string | null;
  createTime: string;
  origin?: string;
  /** 会话默认调用上下文 */
  invokeContext?: Record<string, string | number | boolean> | null;
}

/** 列表项 */
export interface SessionListVO {
  num: string;
  agentNum: string;
  agentVersionNum: string;
  title?: string;
  lastMessageAt?: string | null;
  origin?: string;
  createTime?: string;
}

/** 详情：含会话元信息 + 当前页消息。缺省为第 1 页、每页 200 条。 */
export interface SessionDetailVO {
  num: string;
  agentNum: string;
  agentVersionNum: string;
  skillHint?: string | null;
  title?: string;
  createTime: string;
  origin?: string;
  /** 会话默认调用上下文 */
  invokeContext?: Record<string, string | number | boolean> | null;
  /** 当前消息页码，从 1 开始 */
  pageNo?: number;
  /** 每页消息条数，缺省 200，最大 200 */
  pageSize?: number;
  /** 该会话的消息总数 */
  total?: number;
  /** 当前页消息，时间正序 */
  messages: MessageVO[];
  /** 按当前页消息汇总的轮次。历史消息不在此列表。 */
  turns: SessionTurnVO[];
}

/**
 * SSE invoke 请求 — 匹配后端 DebugInvokeRequest 的 @JsonProperty 字段命名（snake_case）。
 * agentNum 后端无 @JsonProperty，保持 camelCase。
 * input 与 attachments 至少一个有内容（纯附件合法）。
 */
export interface DebugInvokeRequest {
  agentNum: string;
  /** 复用会话 num；空则后端按 traceId 新建会话 */
  session_num?: string;
  /** 用户输入；可与 attachments 二选一或并存；续传时必须空 */
  input?: string | Record<string, any>;
  /** 输入类型；有附件时用 multimodal；续传时可省略 */
  input_type?: 'text' | 'json' | 'multimodal';
  /** 已上传登记的附件引用 */
  attachments?: AttachmentRef[];
  skill_hint?: string;
  /**
   * 2026-07-28 版本化调试：目标 Agent 版本。
   * 空 = 当前在线版本；'DRAFT' = 草稿态版本；'vX.Y.Z' = 指定历史 / 发布版本。
   */
  target_version?: string;
  /** 调用上下文：用于系统提示词 {{key}} 替换并合并进会话默认上下文 */
  context?: Record<string, string | number | boolean>;
  /** 纯续传：不启新一轮，从缓冲接着推 */
  resume?: boolean;
  /** 可选 runId */
  run_id?: string;
  /** 已收到的最后一条 SSE id（runId:seq） */
  last_event_id?: string;
}

/* ============================================================
 * AgentScope Event 协议（BE 直接返回 Flux<io.agentscope.core.agent.Event>）
 * SSE 帧不带 event: 字段，每条 data 是裸 Event JSON：
 *   data: {"type":"REASONING","message":{...},"isLast":false,"source":null}
 * ============================================================ */

/** AgentScope EventType 枚举 — 见 io.agentscope.core.agent.EventType */
export type AgentEventType =
  | 'REASONING'      // LLM 思考/文本/工具调用请求（流式，可多 chunk）
  | 'TOOL_RESULT'    // 工具执行结果（流式工具可多 chunk）
  | 'HINT'           // RAG/Memory/Plan 注入的提示信息（单条）
  | 'AGENT_RESULT'   // 最终响应（默认不在流里，避免与 REASONING 重复）
  | 'SUMMARY';       // 达到 maxIters 的兜底总结

/**
 * Msg 内的 ContentBlock 联合类型 — 字段名严格对齐 AgentScope Java 1.0.x 的 JSON 序列化形态。
 * 关键约定（来自 io.agentscope.core.message.* 源码）：
 * - ThinkingBlock 的字段叫 thinking 不是 text；
 * - ToolResultBlock.id 同时是 tool_use 的 id（用于关联）；
 * - ToolResultBlock.output 是 ContentBlock[] 不是字符串。
 *
 * tool_use 的 fragment 协议：
 * - 首帧：name 是真实工具名，input 是结构化对象（也可能空 {}），content 是参数 JSON 字符串的第一段
 * - 后续帧：name === '__fragment__'，content 是参数 JSON 字符串的后续增量
 * - 同一次工具调用的所有帧共享同一个 id；FE 按 id 拼接 content 得到完整参数 JSON
 */
export type AgentContentBlock =
  | { type: 'text'; text: string }
  | { type: 'thinking'; thinking: string; metadata?: Record<string, unknown> }
  | {
      type: 'tool_use';
      id: string;
      name: string;
      input?: Record<string, unknown>;
      /** fragment 协议下的参数 JSON 增量；按 id 拼接 */
      content?: string;
      metadata?: Record<string, unknown>;
    }
  | { type: 'tool_result'; id: string; name?: string; output?: AgentContentBlock[]; metadata?: Record<string, unknown> }
  | { type: 'image' | 'audio' | 'video'; [k: string]: unknown };

/** AgentScope Msg（FE 关心字段） */
export interface AgentMsg {
  /** 同一逻辑消息的所有 chunk + 最终 PostReasoning 快照共享同一 id，用于跨帧去重 */
  id?: string;
  role: 'USER' | 'ASSISTANT' | 'TOOL' | 'SYSTEM';
  content: AgentContentBlock[];
  name?: string;
  /** Token 用量；常见于 REASONING isLast / AGENT_RESULT */
  usage?: ChatUsage;
}

/** AgentScope ChatUsage（message.usage） */
export interface ChatUsage {
  inputTokens: number;
  outputTokens: number;
  cachedTokens?: number;
  /** 秒 */
  time?: number;
  /** inputTokens + outputTokens；序列化时可能出现 */
  totalTokens?: number;
}

/** BE 在 SSE 流里发出的单条事件 — 与 Java Event 类一一对应 */
export interface AgentScopeEvent {
  type: AgentEventType;
  message: AgentMsg;
  /** 同一 EventType 的多 chunk 序列里，true 标记最后一片 */
  isLast: boolean;
  /** SDK 事件来源。当前不启用子 Agent，顶层事件此处为空 */
  source?: { agentName?: string } | null;
}

/**
 * FE 内部解析后的统一壳子。
 * - 默认通道 event 缺省时为 'message'，携带 AgentScopeEvent
 * - {@code event: Sandbox.Status}：会话沙箱状态机（PREPARING/READY/FAILED）
 * - 'error' 通道仅在 FE 自己 onError 兜底时构造
 */
export type SandboxStatusPhase = 'IDLE' | 'PREPARING' | 'READY' | 'FAILED';

export interface SandboxStatusPayload {
  sessionNum?: string;
  phase: SandboxStatusPhase | string;
  instanceId?: string;
  message?: string;
  ts?: number;
}

export type UserInputSsePayload = PendingUserInput & Record<string, unknown>;

export type SsePlatformEvent =
  | { event: 'message'; data: AgentScopeEvent; id?: string }
  | { event: 'Sandbox.Status'; data: SandboxStatusPayload; id?: string }
  | { event: 'run_started'; data: { runId?: string; sessionNum?: string; status?: string }; id?: string }
  | { event: 'run_finished'; data: { runId?: string; status?: string }; id?: string }
  | { event: 'user_input.required'; data: UserInputSsePayload; id?: string }
  | { event: 'user_input.accepted'; data: Record<string, unknown>; id?: string }
  | { event: 'user_input.rejected'; data: Record<string, unknown>; id?: string }
  | { event: 'agent.plan'; data: { runId?: string; sessionId?: string; steps?: { title?: string; status?: string }[] }; id?: string }
  | { event: 'agent.usage'; data: { runId?: string; sessionId?: string; used?: number; size?: number; cost?: string }; id?: string }
  | { event: 'error'; data: { code?: number; message: string; trace_id?: string }; id?: string };

/* ============================================================
 * AssistantSegment — 按到达顺序的实时流分段（替代"类型分桶"）
 * 见 .planning/plans/streamed-hopping-tiger.md
 *
 * 设计要点：
 * - 同类相邻段合并（连续 thinking 帧拼成 1 个 thinking segment）
 * - 类型切换开新段（thinking → text 之间不合并）
 * - tool_use 按 toolCallId 匹配，fragment 帧追加 argsBuffer
 *
 * user_form 随助手消息 segments 落库，历史回放与本轮流式共用同一渲染。
 * ============================================================ */
export type AssistantSegment =
  | { kind: 'thinking'; text: string }
  | { kind: 'text'; text: string }
  | {
      kind: 'user_form';
      /** submitted | cancelled */
      status: 'submitted' | 'cancelled';
      /** 与 PendingUserInput 同形，供只读卡片渲染 */
      form: PendingUserInput;
      values?: Record<string, unknown>;
    }
  | {
      kind: 'tool_use';
      toolCallId: string;
      /** 首帧的真实工具名；fragment 帧（name === '__fragment__'）不覆盖 */
      toolName: string;
      /** fragment.content 增量拼接的参数 JSON 字符串，可能未拼完（尾部不闭合） */
      argsBuffer: string;
      /** 首帧给的结构化 input（如有）；只有真名首帧能填，后续不覆盖 */
      input?: Record<string, unknown>;
      status: 'pending' | 'success' | 'error';
      output?: unknown;
      latencyMs?: number;
      startedAt?: string;
      error?: string;
    };
