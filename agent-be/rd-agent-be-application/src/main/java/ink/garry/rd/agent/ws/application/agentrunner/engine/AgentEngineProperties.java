package ink.garry.rd.agent.ws.application.agentrunner.engine;

import java.time.Duration;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * OpenCode 沙箱工具桥配置（{@code app.agent-engine.*}）。
 * <p>
 * {@link #bridgeBaseUrl} 必须是沙箱网络可达的 agent-be 根地址（无尾斜杠）；
 * 本机 127.0.0.1 对云上 Pod 不可达。
 */
@Data
@ConfigurationProperties(prefix = "app.agent-engine")
public class AgentEngineProperties {

    /** 服务间令牌；空则工具桥拒绝所有回调。 */
    private String bridgeToken = "";

    /**
     * 沙箱回调 agent-be 的根 URL（如 {@code https://agent-be.example.com}），无尾斜杠。
     */
    private String bridgeBaseUrl = "";

    /**
     * 沙箱回拨 FunctionCall 工具桥的最长等待。
     * <p>
     * 长任务里的工具可能跑很久，默认 4 小时；仍受 run 最大时长约束。
     */
    private Duration toolTimeout = Duration.ofHours(4);
}
