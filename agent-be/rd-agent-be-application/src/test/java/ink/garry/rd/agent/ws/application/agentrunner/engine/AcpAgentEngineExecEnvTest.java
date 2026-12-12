package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;

import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ACP 脚本环境注入：提示词门控与 turn env 构成（不含入站头进启动环境）。
 */
class AcpAgentEngineExecEnvTest {

    @Test
    @DisplayName("headerEnvInjectEnabled=true 时追加包装脚本调用约定")
    void appendExecWrapperHint_whenEnabled() {
        String prompt = AcpAgentEngine.appendExecWrapperHint("hello", true);
        assertThat(prompt)
                .startsWith("hello")
                .contains("bash .agentops-exec.sh")
                .contains("不要直接调用 python3");
    }

    @Test
    @DisplayName("headerEnvInjectEnabled=false/null 时不追加提示词")
    void appendExecWrapperHint_whenDisabled() {
        assertThat(AcpAgentEngine.appendExecWrapperHint("hello", false)).isEqualTo("hello");
        assertThat(AcpAgentEngine.appendExecWrapperHint("hello", null)).isEqualTo("hello");
        assertThat(AcpAgentEngine.appendExecWrapperHint(null, false)).isEmpty();
    }

    @Test
    @DisplayName("turnEnvMap 合并 OC_MODEL_ID，可供 renderEnvFile 生成 turn.sh")
    void turnEnvMap_includesModelIdForShellFile() {
        Map<String, String> turnEnv = new LinkedHashMap<>();
        turnEnv.put("API_TOKEN", "tok");
        turnEnv.put("AGENTOPS_SESSION_NUM", "SES1");
        ModelCredential credential = new ModelCredential("gpt-test", "https://api.example.com", "k");

        Map<String, String> merged = AcpAgentEngine.turnEnvMap(turnEnv, credential);
        String sh = HeaderEnvInjector.renderEnvFile(merged);

        assertThat(merged).containsEntry("OC_MODEL_ID", "gpt-test");
        assertThat(sh)
                .contains("export API_TOKEN='tok'")
                .contains("export OC_MODEL_ID='gpt-test'");
        assertThat(AcpAgentEngine.engineStartEnv("SES1", "/workspace/opencode/SES1/.agentops-data"))
                .doesNotContainKey("API_TOKEN");
    }
}
