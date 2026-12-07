package ink.garry.rd.agent.ws.adapter.agent;

import ink.garry.rd.agent.ws.application.agentrunner.engine.AgentEngineProperties;
import ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeToolBridgeService;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.common.Result;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import jakarta.annotation.Resource;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import lombok.Data;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 沙箱里的 OpenCode 回调已绑定工具。业务调用方不要使用。
 */
@RestController
@RequestMapping("/api/v1/internal/agent-engine")
public class AgentEngineToolController {

    @Resource
    private AgentEngineProperties agentEngineProperties;
    @Resource
    private OpenCodeToolBridgeService openCodeToolBridgeService;
    @Resource(name = "agentRunExecutor")
    private Executor agentRunExecutor;

    /**
     * 工具执行可能长达数小时：放到虚拟线程池，请求线程立即归还 Tomcat。
     *
     * @param token 服务间令牌
     * @param body  工具名和参数
     * @return 工具文本结果
     */
    @PostMapping("/tool")
    public CompletableFuture<Result<Map<String, String>>> tool(
            @RequestHeader(value = "X-Agent-Engine-Token", required = false) String token,
            @RequestBody ToolCall body) {
        String expected = agentEngineProperties.getBridgeToken();
        if (expected == null || expected.isBlank() || !expected.equals(token)) {
            throw new BusinessException(BizCode.UNAUTHORIZED.getCode(), "工具桥令牌无效");
        }
        if (body == null || body.getToolName() == null || body.getToolName().isBlank()) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "缺少工具名");
        }
        return CompletableFuture.supplyAsync(() -> {
            try {
                String content = openCodeToolBridgeService.execute(
                        body.getSessionNum(), body.getRunId(), body.getToolName(), body.getArguments());
                return Result.ok(Map.of("content", content == null ? "" : content));
            } catch (BusinessException ex) {
                return Result.<Map<String, String>>fail(ex.getCode(), ex.getMessage());
            } catch (Exception ex) {
                return Result.<Map<String, String>>fail(
                        BizCode.SYSTEM_BUSY.getCode(), ex.getMessage());
            }
        }, agentRunExecutor);
    }

    /** 沙箱回调体。 */
    @Data
    public static class ToolCall {
        private String sessionNum;
        private String runId;
        private String toolName;
        private Map<String, Object> arguments;
    }
}
