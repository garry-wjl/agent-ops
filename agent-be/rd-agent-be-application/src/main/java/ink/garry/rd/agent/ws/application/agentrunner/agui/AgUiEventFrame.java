package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * AG-UI 事件帧：附带平台 run 事件游标（{@code runId:seq}），便于断线续传。
 *
 * @param id    平台 SSE 游标，可空（如兜底终止事件）
 * @param event AG-UI 事件
 */
public record AgUiEventFrame(String id, ObjectNode event) {
}
