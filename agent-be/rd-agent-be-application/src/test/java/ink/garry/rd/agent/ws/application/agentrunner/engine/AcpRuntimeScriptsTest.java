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
    @DisplayName("turn 客户端用读超时发现失联，长任务靠心跳保活而不是总时长")
    void turnScript_waitsWholeTurn() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-turn.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("def turn_read_timeout():");
        assertThat(script).contains("conn.settimeout(turn_read_timeout())");
        assertThat(script).contains("ACP_TURN_READ_TIMEOUT_SECONDS");
        assertThat(script).contains("\"maxDurationSeconds\"");
        assertThat(script).contains("TURN_READ_TIMEOUT");
    }

    @Test
    @DisplayName("桥在轮次进行中发心跳、按最大时长兜底，不被空闲退出的 32m 误杀")
    void bridgeScript_keepsLongTurnAlive() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("PING\\t{}");
        assertThat(script).contains("maxDurationSeconds");
        assertThat(script).contains("hitlTimeoutSeconds");
        assertThat(script).contains("not engine.forwarding");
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

    @Test
    @DisplayName("桥透传子 Agent 的 _meta（child-session）供上层归属")
    void bridgeScript_passesChildSessionMeta() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("update.get(\"_meta\")");
        assertThat(script).contains("payload[\"_meta\"]");
    }

    @Test
    @DisplayName("引擎先 SIGTERM 再强杀；SQLite 损坏自动隔离数据目录并重建会话")
    void bridgeScript_recoversCorruptStore() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("ENGINE_STOP_GRACE_SECONDS");
        assertThat(script).contains("signal.SIGTERM");
        assertThat(script).contains("PRAGMA quick_check");
        assertThat(script).contains("CORRUPT_DB_MARKERS");
        assertThat(script).contains("def quarantine_if_corrupt(engine):");
        assertThat(script).contains(".corrupt-");
        assertThat(script).contains("def _restart_engine_once");
        assertThat(script).contains("quarantine_if_corrupt(engine)");
    }

    @Test
    @DisplayName("出现后台子会话时桥延迟 END，等子工具完成且空闲后再收尾")
    void bridgeScript_waitsBackgroundSubagents() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("SUBAGENT_TAIL_IDLE_SECONDS");
        assertThat(script).contains("SUBAGENT_TAIL_MAX_SECONDS");
        assertThat(script).contains("SUBAGENT_TAIL_SETTLE_SECONDS");
        assertThat(script).contains("SUBAGENT_TOOL_NAMES");
        assertThat(script).contains("engine.child_seen");
        assertThat(script).contains("engine.subagent_tool_seen");
        assertThat(script).contains("global SUBAGENT_TAIL_IDLE_SECONDS");
        assertThat(script).contains("def apply_subagent_tail_config(config):");
        assertThat(script).contains("apply_subagent_tail_config(read_json(ENGINE_FILE, {}))");
        assertThat(script).contains("subagentTailIdleSeconds");
        assertThat(script).contains("subagentTailMaxSeconds");
        assertThat(script).contains("subagentTailSettleSeconds");
        assertThat(script).contains("\"cancelled\"");
        assertThat(script).contains("子会话收尾开始");
    }

    @Test
    @DisplayName("引擎冷启动先于握手退出时，桥回收进程组并重试，只在存活时写就绪")
    void bridgeScript_retriesEngineStartup() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("STARTUP_MAX_ATTEMPTS = 3");
        assertThat(script).contains("def start_engine_with_retry(engine, state, form_enabled):");
        assertThat(script).contains("start_engine_with_retry(engine, state, form_enabled)");
        assertThat(script).contains("def alive(self):");
        assertThat(script).contains("引擎在 initialize 后退出");
        assertThat(script).contains("引擎在 session/new 后退出");
        assertThat(script).contains("引擎启动失败（第 %d/%d 次）");
        assertThat(script).contains("start_new_session=True");
        assertThat(script).contains("os.killpg(os.getpgid(process.pid), signal.SIGKILL)");
    }

    @Test
    @DisplayName("MCP 配置变化时强制 session/new，FunctionCall 本地 MCP 才能注册")
    void bridgeScript_rebuildsSessionWhenMcpChanges() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("def open_session(engine, force_new=False):");
        assertThat(script).contains("existing = None if force_new else read_session()");
        assertThat(script).contains("def mcp_fingerprint(servers):");
        assertThat(script).contains("def reconcile_session(engine, state):");
        assertThat(script).contains("force_new=force_new");
        assertThat(script).contains("if not engine.forwarding and reconcile_session(engine, state):");
    }

    @Test
    @DisplayName("桥重启后据会话 MCP 指纹决定重建，避免续接的旧会话看不到 FunctionCall 工具")
    void bridgeScript_persistsSessionMcpFingerprint() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("SESSION_MCP_FILE = \".agentops-acp-session.mcp\"");
        assertThat(script).contains("def write_session(session_id, session_mcp=None):");
        assertThat(script).contains("write_session(session_id, mcp_fingerprint(mcp))");
        assertThat(script).contains("def read_session_mcp():");
        assertThat(script).contains("def session_mcp_mismatch():");
        assertThat(script).contains("force_new = session_mcp_mismatch()");
        assertThat(script).contains("session_id, session_new = open_session(engine, force_new=force_new)");
        assertThat(script).contains("engine.session_id = session_id");
        assertThat(script).contains("state[\"mcp_fingerprint\"] = read_session_mcp() or \"[]\"");
    }

    @Test
    @DisplayName("Skill 指纹变化时重启引擎并强制新建会话，绕过引擎进程级技能缓存")
    void bridgeScript_restartsEngineWhenSkillsChange() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("SKILLS_STAMP_FILE = \".agentops-skills.sha\"");
        assertThat(script).contains("def read_skills_stamp():");
        assertThat(script).contains("skills_stamp = read_skills_stamp()");
        assertThat(script).contains("skills_changed = skills_stamp != state.get(\"skills_stamp\", \"\")");
        assertThat(script).contains("def read_opencode_config_stamp():");
        assertThat(script).contains("config_changed = config_stamp != state.get(\"opencode_config_stamp\", \"\")");
        assertThat(script).contains("force_new_extra=skills_changed or config_changed");
        assertThat(script).contains("state[\"skills_stamp\"] = read_skills_stamp()");
    }

    @Test
    @DisplayName("桥启动即写脚本指纹，平台据此淘汰旧桥让热修生效")
    void bridgeScript_recordsRunningHash() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("RUNNING_HASH_FILE = \".agentops-acp.running.sha\"");
        assertThat(script).contains("def write_running_hash():");
        int hashIndex = script.indexOf("    write_running_hash()");
        int pidIndex = script.indexOf("    with open(os.path.join(ROOT, PID_FILE), \"w\"");
        assertThat(hashIndex).isGreaterThan(0);
        assertThat(pidIndex).isGreaterThan(hashIndex);
    }

    @Test
    @DisplayName("新沙箱续接失效会话（session not found）时清指针并重建会话重试一次")
    void bridgeScript_recoversLostSession() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("def clear_session():");
        assertThat(script).contains("def is_session_lost(error):");
        assertThat(script).contains("\"session not found\" in message");
        assertThat(script).contains("engine.forwarded == 0 and is_session_lost(err)");
        assertThat(script).contains("clear_session()");
        assertThat(script).contains("会话在引擎侧不存在，重建会话后重试本轮");
    }

    @Test
    @DisplayName("桥轮次 finally 同时删除 turn JSON 与 turn.sh，避免密钥残留")
    void bridgeScript_deletesTurnShInFinally() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("ENV_TURN_SH_FILE = \".agentops-env.turn.sh\"");
        assertThat(script).contains("for name in (ENV_TURN_FILE, ENV_TURN_SH_FILE):");
    }

    @Test
    @DisplayName("turn 客户端下发 attachments，桥以 file:// resource_link 组块")
    void attachmentScripts_useResourceLink() throws Exception {
        Path turn = ENGINE_DIR.resolve("acp-turn.py.tpl");
        Path bridge = ENGINE_DIR.resolve("acp-bridge.py.tpl");
        Assumptions.assumeTrue(Files.exists(turn) && Files.exists(bridge), "脚本模板不在预期路径，跳过");

        assertThat(Files.readString(turn, StandardCharsets.UTF_8))
                .contains("ATTACHMENTS_FILE = \".agentops-attachments.json\"")
                .contains("\"attachments\": attachments");
        assertThat(Files.readString(bridge, StandardCharsets.UTF_8))
                .contains("\"type\": \"resource_link\"")
                .contains("attachment.get(\"uri\")");
    }

    @Test
    @DisplayName("包装脚本用 $0 定位、块状 set -a source turn.sh、无参非零、exec 透传")
    void execWrapperScript_sourcesTurnEnvAndExecs() throws Exception {
        Path tpl = ENGINE_DIR.resolve("acp-exec.sh.tpl");
        Assumptions.assumeTrue(Files.exists(tpl), "脚本模板不在预期路径，跳过");
        String script = Files.readString(tpl, StandardCharsets.UTF_8);

        assertThat(script).contains("dirname \"$0\"");
        assertThat(script).contains("if [ -f ./.agentops-env.turn.sh ]; then");
        assertThat(script).contains("set -a");
        assertThat(script).contains(". ./.agentops-env.turn.sh");
        assertThat(script).contains("set +a");
        assertThat(script).contains("exec \"$@\"");
        assertThat(script).contains("exit 1");
    }
}
