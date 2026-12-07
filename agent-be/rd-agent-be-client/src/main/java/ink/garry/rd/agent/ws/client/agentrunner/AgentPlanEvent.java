package ink.garry.rd.agent.ws.client.agentrunner;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * SSE {@code agent.plan} 载荷：Agent 上报的执行计划。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentPlanEvent {

    public static final String SSE_EVENT = "agent.plan";

    private String runId;
    private String sessionId;
    /** 计划步骤；顺序即执行顺序 */
    private List<Step> steps;

    /**
     * 单个计划步骤。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Step {
        private String title;
        /** pending / in_progress / completed */
        private String status;
    }
}
