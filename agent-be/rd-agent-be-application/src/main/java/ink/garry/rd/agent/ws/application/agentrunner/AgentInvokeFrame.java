package ink.garry.rd.agent.ws.application.agentrunner;

import ink.garry.rd.agent.ws.client.agentrunner.AgentPlanEvent;
import ink.garry.rd.agent.ws.client.agentrunner.AgentUsageEvent;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRequiredEvent;
import ink.garry.rd.agent.ws.client.sandbox.dto.SandboxStatusEvent;
import io.agentscope.core.agent.Event;
import lombok.Getter;

/**
 * 调试台 / Open SSE 统一帧：AgentScope {@link Event}、沙箱状态、用户表单 HITL、执行计划与用量。
 */
@Getter
public final class AgentInvokeFrame {

    private final String sseEventName;
    private final Event agentEvent;
    private final SandboxStatusEvent sandboxStatus;
    private final UserInputRequiredEvent userInputRequired;
    private final Object userInputStatusPayload;
    private final AgentPlanEvent plan;
    private final AgentUsageEvent usage;
    /** 保活/活动标记帧：只参与活跃超时与 TTL 续期，不下发 SSE、不落事件流 */
    private final boolean activity;

    private AgentInvokeFrame(String sseEventName, Event agentEvent, SandboxStatusEvent sandboxStatus,
                             UserInputRequiredEvent userInputRequired, Object userInputStatusPayload,
                             AgentPlanEvent plan, AgentUsageEvent usage, boolean activity) {
        this.sseEventName = sseEventName;
        this.agentEvent = agentEvent;
        this.sandboxStatus = sandboxStatus;
        this.userInputRequired = userInputRequired;
        this.userInputStatusPayload = userInputStatusPayload;
        this.plan = plan;
        this.usage = usage;
        this.activity = activity;
    }

    public static AgentInvokeFrame agent(Event event) {
        return new AgentInvokeFrame(null, event, null, null, null, null, null, false);
    }

    public static AgentInvokeFrame sandboxStatus(SandboxStatusEvent status) {
        return new AgentInvokeFrame(SandboxStatusEvent.SSE_EVENT, null, status, null, null, null, null, false);
    }

    public static AgentInvokeFrame userInputRequired(UserInputRequiredEvent event) {
        return new AgentInvokeFrame(UserInputRequiredEvent.SSE_EVENT, null, null, event, null, null, null, false);
    }

    public static AgentInvokeFrame userInputAccepted(Object payload) {
        return new AgentInvokeFrame(UserInputRequiredEvent.SSE_ACCEPTED, null, null, null, payload, null, null, false);
    }

    public static AgentInvokeFrame userInputRejected(Object payload) {
        return new AgentInvokeFrame(UserInputRequiredEvent.SSE_REJECTED, null, null, null, payload, null, null, false);
    }

    public static AgentInvokeFrame plan(AgentPlanEvent event) {
        return new AgentInvokeFrame(AgentPlanEvent.SSE_EVENT, null, null, null, null, event, null, false);
    }

    public static AgentInvokeFrame usage(AgentUsageEvent event) {
        return new AgentInvokeFrame(AgentUsageEvent.SSE_EVENT, null, null, null, null, null, event, false);
    }

    /**
     * 引擎/桥的保活心跳：让上层活跃超时与 run TTL 知道本轮仍在跑。
     *
     * @return 活动标记帧
     */
    public static AgentInvokeFrame activity() {
        return new AgentInvokeFrame(null, null, null, null, null, null, null, true);
    }

    public boolean isAgentEvent() {
        return agentEvent != null;
    }

    public boolean isSandboxStatus() {
        return sandboxStatus != null;
    }

    public boolean isUserInputRequired() {
        return userInputRequired != null;
    }

    public boolean isUserInputStatus() {
        return userInputStatusPayload != null
                && (UserInputRequiredEvent.SSE_ACCEPTED.equals(sseEventName)
                || UserInputRequiredEvent.SSE_REJECTED.equals(sseEventName));
    }

    public boolean isPlan() {
        return plan != null;
    }

    public boolean isUsage() {
        return usage != null;
    }
}
