package ink.garry.rd.agent.ws.client.agentrunner;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * SSE {@code agent.usage} 载荷：流式过程中上报的上下文用量。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentUsageEvent {

    public static final String SSE_EVENT = "agent.usage";

    private String runId;
    private String sessionId;
    /** 已用 token */
    private Integer used;
    /** 上下文窗口 */
    private Integer size;
    /** 成本展示串，如 0.0012 USD */
    private String cost;
}
