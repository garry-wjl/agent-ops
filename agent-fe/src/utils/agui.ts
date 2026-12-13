/**
 * 调试台 ↔ AG-UI 适配。
 * - {@link buildAgUiInvokeBody}：把调试台请求转成 AG-UI RunAgentInput（平台扩展放 forwardedProps）。
 * - {@link agUiToPlatformEvents}：把 AG-UI SSE 事件翻译回调试台既有的事件模型
 *   （SsePlatformEvent + AgentScopeEvent），复用 useInvokeStream 的渲染/HITL/续传逻辑。
 */
import type {
  AgentContentBlock,
  AgentScopeEvent,
  DebugInvokeRequest,
  SsePlatformEvent,
} from "@/types";

type RecordLike = Record<string, any>;

function isRecord(value: unknown): value is RecordLike {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function str(value: unknown): string | undefined {
  if (value === null || value === undefined) return undefined;
  return String(value);
}

/**
 * 构建 AG-UI 请求体。
 *
 * @param req    调试台请求
 * @param opts   续传参数（resume 时把 lastEventId/sessionNum/runId 带进 forwardedProps）
 */
export function buildAgUiInvokeBody(
  req: DebugInvokeRequest,
  opts?: {
    resume?: boolean;
    sessionNum?: string;
    runId?: string;
    lastEventId?: string;
  },
): Record<string, unknown> {
  const resume = !!opts?.resume;
  const forwardedProps: Record<string, unknown> = {
    agentNum: req.agentNum,
    targetVersion: req.target_version,
    context: req.context,
    attachments: req.attachments,
  };
  if (resume) {
    forwardedProps.resume = true;
    if (opts?.lastEventId) forwardedProps.lastEventId = opts.lastEventId;
  }

  const body: Record<string, unknown> = {
    threadId: resume ? (opts?.sessionNum ?? req.session_num) : req.session_num,
    messages: [],
    forwardedProps,
  };
  const runId = resume ? (opts?.runId ?? req.run_id) : req.run_id;
  if (runId) body.runId = runId;

  if (!resume && req.input !== undefined && req.input !== null) {
    body.messages = [
      {
        id: `msg-${Date.now()}`,
        role: "user",
        content:
          typeof req.input === "string" ? req.input : JSON.stringify(req.input),
      },
    ];
  }
  return body;
}

/**
 * AG-UI 事件 → 调试台事件。
 * 子 Agent 的文本/思考/工具帧不进入父会话展示（与旧调试台一致），
 * 但父 Agent 发起子任务的 tool_use / tool_result 仍保留。
 */
export function agUiToPlatformEvents(
  raw: unknown,
  id?: string,
): SsePlatformEvent[] {
  if (!isRecord(raw)) return [];
  const type = str(raw.type) ?? "";

  switch (type) {
    case "RUN_STARTED":
      return [
        withId(
          {
            event: "run_started",
            data: { runId: str(raw.runId), sessionNum: str(raw.threadId) },
          },
          id,
        ),
      ];
    case "RUN_FINISHED": {
      const out: SsePlatformEvent[] = [];
      const usage = isRecord(raw.metadata) ? raw.metadata.usage : undefined;
      if (isRecord(usage)) {
        out.push(withId({ event: "message", data: agentResult(usage) }, id));
      }
      const status = str(raw.outcome?.type) ?? "DONE";
      out.push(
        withId(
          { event: "run_finished", data: { runId: str(raw.runId), status } },
          id,
        ),
      );
      return out;
    }
    case "RUN_ERROR":
      return [
        withId(
          {
            event: "error",
            data: {
              message: str(raw.message) ?? "调用失败",
              code: typeof raw.code === "number" ? raw.code : undefined,
            },
          },
          id,
        ),
      ];
    case "TEXT_MESSAGE_CONTENT":
      if (raw.subagentRunId || typeof raw.delta !== "string" || !raw.delta)
        return [];
      return [
        withId(
          messageEvent(str(raw.messageId), { type: "text", text: raw.delta }),
          id,
        ),
      ];
    case "REASONING_MESSAGE_CONTENT":
      if (raw.subagentRunId || typeof raw.delta !== "string" || !raw.delta)
        return [];
      return [
        withId(
          messageEvent(str(raw.messageId), {
            type: "thinking",
            thinking: raw.delta,
          }),
          id,
        ),
      ];
    case "TOOL_CALL_START":
      if (isChildSubagentEvent(raw)) return [];
      return [
        withId(
          messageEvent(str(raw.parentMessageId) ?? str(raw.toolCallId), {
            type: "tool_use",
            id: str(raw.toolCallId) ?? "",
            name: str(raw.toolCallName) ?? "unknown",
            content: "",
          }),
          id,
        ),
      ];
    case "TOOL_CALL_ARGS":
      if (isChildSubagentEvent(raw)) return [];
      return [
        withId(
          messageEvent(str(raw.toolCallId), {
            type: "tool_use",
            id: str(raw.toolCallId) ?? "",
            name: "__fragment__",
            content: typeof raw.delta === "string" ? raw.delta : "",
          }),
          id,
        ),
      ];
    case "TOOL_CALL_RESULT": {
      if (isChildSubagentEvent(raw)) return [];
      const toolCallId = str(raw.toolCallId);
      if (!toolCallId) return [];
      return [
        withId(
          messageEvent(
            undefined,
            {
              type: "tool_result",
              id: toolCallId,
              output: toOutputBlocks(raw.content),
            },
            "TOOL_RESULT",
          ),
          id,
        ),
      ];
    }
    case "CUSTOM":
      return customEvents(raw, id);
    case "STATE_DELTA":
      return stateDeltaEvents(raw, id);
    default:
      return [];
  }
}

function customEvents(raw: RecordLike, id?: string): SsePlatformEvent[] {
  const name = str(raw.name) ?? "";
  const value = isRecord(raw.value) ? raw.value : {};
  switch (name) {
    case "agentops.sandbox_status":
      return [withId({ event: "Sandbox.Status", data: value as any }, id)];
    case "agentops.user_input_required":
      return [withId({ event: "user_input.required", data: value as any }, id)];
    case "agentops.user_input_accepted":
      return [withId({ event: "user_input.accepted", data: value }, id)];
    case "agentops.user_input_rejected":
      return [withId({ event: "user_input.rejected", data: value }, id)];
    case "agentops.agent.plan":
      return [withId({ event: "agent.plan", data: value as any }, id)];
    case "agentops.agent.usage":
      return [withId({ event: "agent.usage", data: usagePayload(value) }, id)];
    default:
      // 子 Agent 生命周期、hint 等：调试台不展示
      return [];
  }
}

function stateDeltaEvents(raw: RecordLike, id?: string): SsePlatformEvent[] {
  const delta = Array.isArray(raw.delta) ? raw.delta : [];
  const out: SsePlatformEvent[] = [];
  for (const op of delta) {
    if (!isRecord(op) || !isRecord(op.value)) continue;
    if (op.path === "/sandbox") {
      out.push(withId({ event: "Sandbox.Status", data: op.value as any }, id));
    } else if (op.path === "/usage") {
      out.push(
        withId({ event: "agent.usage", data: usagePayload(op.value) }, id),
      );
    }
  }
  return out;
}

function usagePayload(value: RecordLike) {
  const used =
    typeof value.used === "number"
      ? value.used
      : (typeof value.inputTokens === "number" ? value.inputTokens : 0) +
        (typeof value.outputTokens === "number" ? value.outputTokens : 0);
  return {
    used,
    size: typeof value.size === "number" ? value.size : undefined,
    cost: typeof value.cost === "string" ? value.cost : undefined,
  };
}

function agentResult(usage: RecordLike): AgentScopeEvent {
  return {
    type: "AGENT_RESULT",
    isLast: true,
    message: { role: "ASSISTANT", content: [], usage: usage as any },
  };
}

function messageEvent(
  messageId: string | undefined,
  block: AgentContentBlock,
  eventType: "REASONING" | "TOOL_RESULT" = "REASONING",
): SsePlatformEvent {
  return {
    event: "message",
    data: {
      type: eventType,
      isLast: false,
      message: {
        id: messageId,
        role: eventType === "TOOL_RESULT" ? "TOOL" : "ASSISTANT",
        content: [block],
      },
    } as AgentScopeEvent,
  };
}

/** 子 Agent 自己的工具调用：toolCallId 与 subagentRunId 不同（父任务的 tool_use 二者相同）。 */
function isChildSubagentEvent(raw: RecordLike): boolean {
  const subagentRunId = str(raw.subagentRunId);
  const toolCallId = str(raw.toolCallId);
  return !!subagentRunId && !!toolCallId && toolCallId !== subagentRunId;
}

function toOutputBlocks(content: unknown): AgentContentBlock[] {
  if (content === null || content === undefined) return [];
  if (typeof content === "string") return [{ type: "text", text: content }];
  if (Array.isArray(content)) {
    const typed = content.every(
      (item) => isRecord(item) && typeof item.type === "string",
    );
    if (typed) return content as AgentContentBlock[];
    return [{ type: "text", text: JSON.stringify(content, null, 2) }];
  }
  if (isRecord(content)) {
    if (typeof content.text === "string")
      return [{ type: "text", text: content.text }];
    return [{ type: "text", text: JSON.stringify(content, null, 2) }];
  }
  return [{ type: "text", text: String(content) }];
}

function withId<T extends SsePlatformEvent>(event: T, id?: string): T {
  return id ? ({ ...event, id } as T) : event;
}
