/**
 * 调试台 AG-UI 适配单测：请求体构建 + AG-UI 事件 → 调试台事件。
 */
import { describe, expect, it } from "vitest";
import { agUiToPlatformEvents, buildAgUiInvokeBody } from "@/utils/agui";
import type { AgentScopeEvent, DebugInvokeRequest } from "@/types";

function req(overrides: Partial<DebugInvokeRequest> = {}): DebugInvokeRequest {
  return {
    agentNum: "AGT1",
    session_num: "SES1",
    input: "hi",
    target_version: "DRAFT",
    context: { city: "sz" },
    ...overrides,
  };
}

describe("buildAgUiInvokeBody", () => {
  it("开跑：造 user 消息，平台参数进 forwardedProps", () => {
    const body = buildAgUiInvokeBody(
      req({
        attachments: [{ fileId: "f1", name: "a.png", mimeType: "image/png" }],
      }),
    );
    expect(body.threadId).toBe("SES1");
    expect((body.messages as any[])[0]).toMatchObject({
      role: "user",
      content: "hi",
    });
    expect(body.forwardedProps).toMatchObject({
      agentNum: "AGT1",
      targetVersion: "DRAFT",
      context: { city: "sz" },
    });
    expect((body.forwardedProps as any).attachments).toHaveLength(1);
    expect((body.forwardedProps as any).resume).toBeUndefined();
  });

  it("JSON 输入序列化为字符串", () => {
    const body = buildAgUiInvokeBody(req({ input: { question: "why" } }));
    expect((body.messages as any[])[0].content).toBe('{"question":"why"}');
  });

  it("续传：不带 messages，带 resume/lastEventId/runId", () => {
    const body = buildAgUiInvokeBody(req({ input: undefined }), {
      resume: true,
      sessionNum: "SES1",
      runId: "R1",
      lastEventId: "R1:7",
    });
    expect(body.messages).toEqual([]);
    expect(body.runId).toBe("R1");
    expect(body.forwardedProps).toMatchObject({
      resume: true,
      lastEventId: "R1:7",
    });
  });
});

describe("agUiToPlatformEvents", () => {
  it("RUN_STARTED / RUN_FINISHED：映射 runId、threadId、usage", () => {
    const started = agUiToPlatformEvents(
      { type: "RUN_STARTED", threadId: "SES1", runId: "R1" },
      "R1:1",
    );
    expect(started).toEqual([
      {
        event: "run_started",
        data: { runId: "R1", sessionNum: "SES1" },
        id: "R1:1",
      },
    ]);

    const finished = agUiToPlatformEvents({
      type: "RUN_FINISHED",
      runId: "R1",
      outcome: { type: "success" },
      metadata: { usage: { inputTokens: 3, outputTokens: 5 } },
    });
    expect(finished.map((e) => e.event)).toEqual(["message", "run_finished"]);
    const usageEvt = finished[0].data as AgentScopeEvent;
    expect(usageEvt.type).toBe("AGENT_RESULT");
    expect(usageEvt.message.usage).toMatchObject({
      inputTokens: 3,
      outputTokens: 5,
    });
    expect(finished[1].data).toEqual({ runId: "R1", status: "success" });
  });

  it("文本/思考帧转 REASONING；子 Agent 帧丢弃", () => {
    const text = agUiToPlatformEvents({
      type: "TEXT_MESSAGE_CONTENT",
      messageId: "m1",
      delta: "hello",
    });
    expect(text).toHaveLength(1);
    const textEvt = text[0].data as AgentScopeEvent;
    expect(textEvt.type).toBe("REASONING");
    expect(textEvt.message.content[0]).toEqual({ type: "text", text: "hello" });

    const thinking = agUiToPlatformEvents({
      type: "REASONING_MESSAGE_CONTENT",
      messageId: "m1",
      delta: "plan",
    });
    expect((thinking[0].data as AgentScopeEvent).message.content[0]).toEqual({
      type: "thinking",
      thinking: "plan",
    });

    expect(
      agUiToPlatformEvents({
        type: "TEXT_MESSAGE_CONTENT",
        messageId: "child",
        delta: "x",
        subagentRunId: "c1",
      }),
    ).toEqual([]);
  });

  it("工具调用：父任务保留，子 Agent 工具丢弃", () => {
    const start = agUiToPlatformEvents({
      type: "TOOL_CALL_START",
      toolCallId: "c1",
      toolCallName: "search",
      parentMessageId: "m1",
    });
    const startBlock = (start[0].data as AgentScopeEvent).message.content[0];
    expect(startBlock).toMatchObject({
      type: "tool_use",
      id: "c1",
      name: "search",
    });

    const args = agUiToPlatformEvents({
      type: "TOOL_CALL_ARGS",
      toolCallId: "c1",
      delta: '{"q":1}',
    });
    expect((args[0].data as AgentScopeEvent).message.content[0]).toMatchObject({
      type: "tool_use",
      id: "c1",
      name: "__fragment__",
      content: '{"q":1}',
    });

    const parentTask = agUiToPlatformEvents({
      type: "TOOL_CALL_START",
      toolCallId: "task1",
      toolCallName: "task",
      subagentRunId: "task1",
    });
    expect(parentTask).toHaveLength(1);
    expect(
      agUiToPlatformEvents({
        type: "TOOL_CALL_START",
        toolCallId: "child-tool",
        toolCallName: "bash",
        subagentRunId: "task1",
      }),
    ).toEqual([]);

    const result = agUiToPlatformEvents({
      type: "TOOL_CALL_RESULT",
      toolCallId: "c1",
      content: [{ type: "text", text: "24C" }],
    });
    const resultEvt = result[0].data as AgentScopeEvent;
    expect(resultEvt.type).toBe("TOOL_RESULT");
    expect(resultEvt.message.content[0]).toMatchObject({
      type: "tool_result",
      id: "c1",
      output: [{ type: "text", text: "24C" }],
    });
  });

  it("CUSTOM / STATE_DELTA：沙箱、HITL、计划、用量", () => {
    const sandbox = agUiToPlatformEvents({
      type: "CUSTOM",
      name: "agentops.sandbox_status",
      value: { phase: "READY" },
    });
    expect(sandbox).toEqual([
      { event: "Sandbox.Status", data: { phase: "READY" } },
    ]);

    const hitl = agUiToPlatformEvents({
      type: "CUSTOM",
      name: "agentops.user_input_required",
      value: { requestId: "req1", form: { fields: [] } },
    });
    expect(hitl[0].event).toBe("user_input.required");

    const plan = agUiToPlatformEvents({
      type: "CUSTOM",
      name: "agentops.agent.plan",
      value: { steps: [] },
    });
    expect(plan[0].event).toBe("agent.plan");

    const usage = agUiToPlatformEvents({
      type: "STATE_DELTA",
      delta: [
        {
          op: "add",
          path: "/usage",
          value: { inputTokens: 2, outputTokens: 3 },
        },
      ],
    });
    expect(usage).toEqual([
      {
        event: "agent.usage",
        data: { used: 5, size: undefined, cost: undefined },
      },
    ]);
  });

  it("RUN_ERROR → error 事件", () => {
    expect(
      agUiToPlatformEvents({
        type: "RUN_ERROR",
        message: "boom",
        code: "RUN_FAILED",
      }),
    ).toEqual([{ event: "error", data: { message: "boom", code: undefined } }]);
  });
});
