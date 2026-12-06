package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 桥 / 轮次脚本的运行时契约（脚本以模板形式随包发布，无法用 Java 单测直跑，故做关键行守护）。
 * <p>
 * 回归背景：
 * <ul>
 *   <li>轮次客户端 socket 超时沿用 30s 连接超时 → 引擎安静 30s（长工具/长思考）就被踢死，
 *       本轮以「桥未返回 END」失败；</li>
 *   <li>轮次异常结束后引擎侧残留 active prompt，后续每一轮都被拒绝，只能重启引擎回收。</li>
 * </ul>
 */
class AcpRuntimeScriptsTest {

    private static final Path ENGINE_DIR = Path.of(
            "../rd-agent-be-infra/src/main/resources/agentengine");

    @Test
    @DisplayName("turn 客户端按整轮超时等待，不用 30s 空闲超时踢死长轮次")
    void turnScript_waitsWholeTurn() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-turn.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("def turn_timeout_seconds():");
        assertThat(script).contains("conn.settimeout(turn_timeout_seconds())");
    }

    @Test
    @DisplayName("桥在异常轮次后重启引擎回收 active prompt，且旧轮次不会误杀新轮次")
    void bridgeScript_recoversWedgedEngine() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("engine.prompt_pending");
        assertThat(script).contains("def restart(self, form_enabled):");
        assertThat(script).contains("engine.turn_seq == my_turn");
    }
}
