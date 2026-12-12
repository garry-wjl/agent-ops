package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 引擎启动环境契约：只放与会话绑定、跨轮稳定的值，入站头不得进入。
 * <p>
 * 回归背景：生产 ACP 首次调用时，入站头映射出的 {@code API_TOKEN} 进了
 * {@code .agentops-engine.json}，与预热写出的环境不一致 → 桥在本轮开头重启引擎，
 * 旧读线程把 {@code ENGINE_EXIT} 写给当前 turn，整轮直接失败。
 */
class AcpEngineStartEnvTest {

    @Test
    @DisplayName("引擎启动环境只含会话稳定项，不含入站头映射")
    void engineStartEnv_containsOnlyStableKeys() {
        Map<String, String> env = AcpAgentEngine.engineStartEnv("SES1",
                "/workspace/opencode/SES1/.agentops-data");

        assertThat(env).containsOnlyKeys("PYTHONUNBUFFERED", "AGENTOPS_SESSION_NUM", "XDG_DATA_HOME");
        assertThat(env.get("AGENTOPS_SESSION_NUM")).isEqualTo("SES1");
        assertThat(env.get("XDG_DATA_HOME")).isEqualTo("/workspace/opencode/SES1/.agentops-data");
    }

    @Test
    @DisplayName("会话目录按引擎小写名与会话号隔离，并拒绝路径注入")
    void sessionDir_isolatesByEngineAndSession() {
        assertThat(AcpAgentEngine.sessionDir("/workspace/", AcpEngineProfile.OPENCODE, "SES1"))
                .isEqualTo("/workspace/opencode/SES1");
        assertThat(AcpAgentEngine.sessionDir("/workspace", AcpEngineProfile.QWEN_CODE, "SES1"))
                .isEqualTo("/workspace/qwen_code/SES1");
        assertThat(AcpAgentEngine.sessionDir("/workspace", null, "SES1"))
                .isEqualTo("/workspace/opencode/SES1");
        assertThat(AcpAgentEngine.sessionDir("/workspace", AcpEngineProfile.OPENCODE, "../a/b"))
                .isEqualTo("/workspace/opencode/___a_b");
    }

    @Test
    @DisplayName("桥与本地 MCP 所需的工具桥配置注入引擎环境，显式值优先")
    void appendBridgeRuntimeEnv_injectsToolBridgeConfig() {
        AgentEngineProperties props = new AgentEngineProperties();
        props.setBridgeBaseUrl("https://be.example.com/");
        props.setBridgeToken("tok");
        props.setToolTimeout(Duration.ofMinutes(30));

        Map<String, String> env = new HashMap<>();
        env.put("AGENTOPS_BRIDGE_TOKEN", "explicit");
        AcpAgentEngine.appendBridgeRuntimeEnv(env, props);

        assertThat(env).containsEntry("AGENTOPS_BRIDGE_BASE_URL", "https://be.example.com")
                .containsEntry("AGENTOPS_BRIDGE_TOKEN", "explicit")
                .containsEntry("AGENTOPS_TOOL_TIMEOUT_SECONDS", "1800");
    }

    @Test
    @DisplayName("桥脚本用进程代号隔离重启：旧读线程不得向当前 turn 报 ENGINE_EXIT")
    void bridgeTemplate_guardsStaleEngineGeneration() throws Exception {
        Path template = Path.of("../rd-agent-be-infra/src/main/resources/agentengine/acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(template), "桥模板不在预期路径，跳过");

        String script = Files.readString(template, StandardCharsets.UTF_8);
        assertThat(script).contains("self.generation += 1");
        assertThat(script).contains("def reader(self, generation, process):");
        assertThat(script).contains("if generation != self.generation:");
    }
}
