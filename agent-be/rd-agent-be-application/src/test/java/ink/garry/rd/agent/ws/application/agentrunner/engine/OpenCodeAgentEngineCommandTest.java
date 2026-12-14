package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.application.agentrunner.NormalizedInvokeContent;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import io.agentscope.core.message.TextBlock;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * OpenCode 对话走沙箱内的 serve，而不是一次性 run。
 */
class OpenCodeAgentEngineCommandTest {

    @Test
    void serveCommand_startsHttpServiceInWorkspace() {
        String command = OpenCodeAgentEngine.serveScript();

        assertTrue(command.contains("opencode serve --hostname 127.0.0.1 --port 4096"));
        assertTrue(command.contains("/api/session?limit=1"));
        assertFalse(command.contains("opencode run"));
        assertFalse(command.contains("--dir"));
    }

    @Test
    void serveScript_sourcesSessionEnvAndGuardsPid1() {
        String s = OpenCodeAgentEngine.serveScript();
        assertTrue(s.contains(".agentops-env"));
        assertTrue(s.contains("set -a; . ./.agentops-env; set +a"));
        assertTrue(s.contains("/etc/profile.d/agentops-env.sh"));
        assertTrue(s.contains("SERVE_NEED_RELOAD"));
        assertTrue(s.contains(".agentops-env.sha.pending"));
        assertFalse(s.contains("SERVE_ENV_SHELL_ONLY"));
        assertTrue(s.contains("/proc/1/comm"));
        assertTrue(s.contains("SERVE_RESTART"));
    }

    @Test
    void turnScript_forwardsToolPartsAsCallAndResult() {
        String script = OpenCodeAgentEngine.turnScript();
        assertTrue(script.contains("message.part.updated"), script);
        assertTrue(script.contains("part.get(\"type\") == \"tool\""), script);
        assertTrue(script.contains("seen_tool_starts"), script);
        assertTrue(script.contains("seen_tool_ends"), script);
        assertTrue(script.contains("chr(9)"), script);
        assertTrue(script.contains("\"callID\""), script);
        assertTrue(script.contains("session.tool.input.started"), script);
        assertTrue(script.contains("session.tool.input.ended"), script);
        assertTrue(script.contains("session.tool.called"), script);
        assertTrue(script.contains("session.tool.success"), script);
        assertTrue(script.contains("session.tool.failed"), script);
    }

    @Test
    void warmupScript_reloadsAndPromptsIndependentSession() {
        String script = OpenCodeAgentEngine.warmupScript();

        assertTrue(script.contains("/api/location/reload"));
        assertTrue(script.contains("/api/session"));
        assertTrue(script.contains("/prompt"));
        assertTrue(script.contains("\"text\": \"ok\"") || script.contains("\"text\":\"ok\""));
        assertTrue(script.contains(".agentops-warmed"));
        assertFalse(script.contains(".agentops-oc-session"));
        assertTrue(script.contains("providerID"));
        assertEquals("ok", OpenCodeAgentEngine.WARMUP_PROMPT);
    }

    @Test
    void workspaceScriptVersion_bumpedForConfigFill() {
        assertEquals("v20-exec-wrapper", OpenCodeAgentEngine.WORKSPACE_SCRIPT_VERSION);
    }

    @Test
    void serveScript_restartsWhenRuntimeFilesChangeAndHardensEnvCopy() {
        String s = OpenCodeAgentEngine.serveScript();
        // 指纹覆盖 env / FC 工具清单 / OpenCode 配置，任一变化都触发重载
        assertTrue(s.contains(".agentops-fc-tools.json"), s);
        assertTrue(s.contains("opencode.json"), s);
        assertTrue(s.contains("chmod 600 /etc/profile.d/agentops-env.sh"), s);
    }

    @Test
    void unpackBundlePython_restrictsSecretFilePermissions() {
        String script = OpenCodeAgentEngine.unpackBundlePython();
        assertTrue(script.contains("secret_files"));
        assertTrue(script.contains(".agentops-server-password"));
        assertTrue(script.contains(".agentops-env.turn"));
        assertTrue(script.contains(".agentops-env.turn.sh"));
        assertTrue(script.contains("0o600"));
        // ossfs2 卷不支持 chmod，必须吞掉 OSError，否则解包中断、serve 起不来
        assertTrue(script.contains("except OSError:"));
    }

    @Test
    void turnScript_usesNativeStructuredOutputWithPromptFallback() {
        String script = OpenCodeAgentEngine.turnScript();

        // 原生 format：json_schema + 校验重试
        assertTrue(script.contains("json_schema"), script);
        assertTrue(script.contains("retryCount"), script);
        assertTrue(script.contains("native_format_supported"), script);
        assertTrue(script.contains(".agentops-schema.json"), script);
        assertTrue(script.contains("StructuredOutputError"), script);
        assertTrue(script.contains("structured_output"), script);
        assertTrue(script.contains("emit(\"S\\t\""), script);
        // 服务端不认 format 时退回 prompt 约束，行为与旧版一致
        assertTrue(script.contains("native_format_rejected"), script);
        assertTrue(script.contains("只输出符合这个 JSON Schema 的对象"), script);
    }

    @Test
    void buildPrompt_doesNotInjectSchemaText() {
        AgentDTO.ConfigSnapshot snapshot = AgentDTO.ConfigSnapshot.builder()
                .systemPrompt("你是助手")
                .build();
        NormalizedInvokeContent content = NormalizedInvokeContent.builder()
                .text("你好")
                .attachments(List.of())
                .build();

        String prompt = OpenCodeAgentEngine.buildPrompt(snapshot, content, true);

        assertTrue(prompt.contains("你是助手"));
        assertTrue(prompt.contains("你好"));
        assertFalse(prompt.contains("JSON Schema"));
    }

    @Test
    void buildPrompt_substitutesPlatformVariables() {
        AgentDTO.ConfigSnapshot snapshot = AgentDTO.ConfigSnapshot.builder()
                .systemPrompt("订单 {{orderId}}，会话 {{SESSION_NUM}}，缺失 {{absent}}")
                .build();
        NormalizedInvokeContent content = NormalizedInvokeContent.builder()
                .text("你好")
                .attachments(List.of())
                .build();

        String prompt = OpenCodeAgentEngine.buildPrompt(snapshot, content, true,
                Map.of("orderId", "A100", "SESSION_NUM", "SES1"));

        assertTrue(prompt.contains("订单 A100"));
        assertTrue(prompt.contains("会话 SES1"));
        assertFalse(prompt.contains("{{orderId}}"));
        assertFalse(prompt.contains("{{SESSION_NUM}}"));
        // 与平台既有语义一致：缺失变量替换为空串
        assertFalse(prompt.contains("{{absent}}"));
    }

    @Test
    void fcMcpScript_listsToolsAndPostsBridge() {
        String script = OpenCodeAgentEngine.fcMcpScript();
        assertTrue(script.contains(".agentops-fc-tools.json"));
        assertTrue(script.contains("/api/v1/internal/agent-engine/tool"));
        assertTrue(script.contains("X-Agent-Engine-Token"));
        assertTrue(script.contains("AGENTOPS_BRIDGE_BASE_URL"));
        assertTrue(script.contains(".agentops-env.turn"));
        assertTrue(script.contains("load_env()"));
        assertTrue(script.contains("tools/list"));
        assertTrue(script.contains("tools/call"));
    }

    @Test
    void unpackBundleCommand_writesFilesThenStartsServe() {
        String cmd = OpenCodeAgentEngine.unpackBundleCommand("/home/user/workspace", true);
        assertTrue(cmd.contains("cd '/home/user/workspace'"));
        assertTrue(cmd.contains(".agentops-bundle.json"));
        // serve 必须挂在 <<'PY' 同行，不能写在 PY 结束符后面
        assertTrue(cmd.contains("python3 - <<'PY' && bash .agentops-serve.sh"));
        assertFalse(cmd.contains("PY\n &&"));
        assertTrue(OpenCodeAgentEngine.unpackBundlePython().contains("os.makedirs"));
    }

    @Test
    void unpackBundlePython_decodesBinaryResources() {
        String script = OpenCodeAgentEngine.unpackBundlePython();
        assertTrue(script.contains("base64.b64decode"));
        assertTrue(script.contains("b64:"));
        assertTrue(script.contains("\"wb\""));
    }

    @Test
    void workspaceFingerprint_changesWhenModelOrSkillsChange() {
        ModelCredential cred = new ModelCredential("m1", "https://api.example.com", "k");
        AgentDTO.ConfigSnapshot snap = new AgentDTO.ConfigSnapshot();
        snap.setSkillNums(List.of("SK1"));
        snap.setModelId("m1");
        String a = OpenCodeAgentEngine.workspaceFingerprint(snap, cred);
        snap.setSkillNums(List.of("SK1", "SK2"));
        String b = OpenCodeAgentEngine.workspaceFingerprint(snap, cred);
        assertNotEquals(a, b);
        assertEquals(a, OpenCodeAgentEngine.workspaceFingerprint(
                AgentDTO.ConfigSnapshot.builder()
                        .skillNums(List.of("SK1"))
                        .modelId("m1")
                        .build(),
                cred));
        // FC 工具有无会改变 opencode.json 是否挂本地 MCP，必须进指纹
        assertNotEquals(a, OpenCodeAgentEngine.workspaceFingerprint(
                AgentDTO.ConfigSnapshot.builder()
                        .skillNums(List.of("SK1"))
                        .modelId("m1")
                        .build(),
                cred, true));
    }

    @Test
    void turnScript_callsSessionPrompt() {
        String script = OpenCodeAgentEngine.turnScript();

        assertTrue(script.contains("/api/session"));
        assertTrue(script.contains("/prompt"));
        assertTrue(script.contains("/api/event"));
        assertTrue(script.contains("session.text.delta"));
        assertTrue(script.contains("providerID"));
        assertTrue(script.contains("live.write"));
        assertTrue(script.contains("sys.stdout.write"));
        assertTrue(script.contains("sys.stdout.flush"));
        assertTrue(script.contains("form.created"));
        assertTrue(script.contains("permission.asked"));
        assertTrue(script.contains("/permission/"));
        assertTrue(script.contains("\"decision\": \"once\""));
        assertTrue(script.contains("OC_USER_INPUT"));
        assertTrue(script.contains("/form/"));
        assertTrue(script.contains("poll_forms"));
        assertTrue(script.contains("emit(\"Q\\t\""));
        assertTrue(script.contains("mark(\"prompt_sent\")"));
        assertFalse(script.contains("time.sleep(0.2)"));
        assertFalse(script.contains("os.fsync"));
        assertFalse(script.contains("opencode run"));
    }

    @Test
    void openAiCompatibleBase_appendsV1Once() {
        assertTrue(OpenCodeAgentEngine.openAiCompatibleBase("https://api.deepseek.com").endsWith("/v1"));
        assertTrue(OpenCodeAgentEngine.openAiCompatibleBase("https://api.deepseek.com/v1/").endsWith("/v1"));
        assertFalse(OpenCodeAgentEngine.openAiCompatibleBase("https://api.deepseek.com/v1").endsWith("/v1/v1"));
    }

    @Test
    void emitOpenCodeTextFrame_oneDeltaOneFrameWithStableMessageId() {
        OpenCodeAgentEngine.StreamEmitState state = new OpenCodeAgentEngine.StreamEmitState("demo-agent");
        List<String> pieces = new ArrayList<>();
        Flux.<AgentInvokeFrame>create(emitter -> {
                    OpenCodeAgentEngine.emitOpenCodeTextFrame("你好", state, emitter);
                    OpenCodeAgentEngine.emitOpenCodeTextFrame("世界", state, emitter);
                    emitter.complete();
                })
                .doOnNext(frame -> {
                    assertEquals(state.messageId, frame.getAgentEvent().getMessage().getId());
                    TextBlock block = (TextBlock) frame.getAgentEvent().getMessage().getContent().get(0);
                    pieces.add(block.getText());
                    assertEquals("demo-agent", frame.getAgentEvent().getMessage().getName());
                    assertFalse(frame.getAgentEvent().isLast());
                })
                .blockLast();

        assertEquals(List.of("你好", "世界"), pieces);
        assertEquals("你好世界", state.answer.toString());
    }

    @Test
    void parseUsage_readsOpenCodeTokenFields() {
        var usage = OpenCodeAgentEngine.parseUsage("{\"inputTokens\":10,\"outputTokens\":2,\"cachedTokens\":1}");
        assertEquals(10, usage.getInputTokens());
        assertEquals(2, usage.getOutputTokens());
        assertEquals(1, usage.getCachedTokens());
    }

    @Test
    void parseUsage_readsOpenCodeNativeCacheShape() {
        var usage = OpenCodeAgentEngine.parseUsage(
                "{\"input\":10,\"output\":2,\"cache\":{\"read\":4,\"write\":0}}");

        assertEquals(10, usage.getInputTokens());
        assertEquals(2, usage.getOutputTokens());
        assertEquals(4, usage.getCachedTokens());
    }

    @Test
    void parseUsage_readsAcpCachedReadTokens() {
        var usage = OpenCodeAgentEngine.parseUsage(
                "{\"inputTokens\":1200,\"outputTokens\":340,\"totalTokens\":1540,\"cachedReadTokens\":900}");

        assertEquals(1200, usage.getInputTokens());
        assertEquals(340, usage.getOutputTokens());
        assertEquals(900, usage.getCachedTokens());
    }

    @Test
    void parseUsage_readsSnakeCaseAndOpenAiCacheDetails() {
        var snake = OpenCodeAgentEngine.parseUsage(
                "{\"input_tokens\":10,\"output_tokens\":2,\"cached_read_tokens\":6}");
        assertEquals(10, snake.getInputTokens());
        assertEquals(6, snake.getCachedTokens());

        var openAi = OpenCodeAgentEngine.parseUsage(
                "{\"prompt_tokens\":10,\"completion_tokens\":2,"
                        + "\"prompt_tokens_details\":{\"cached_tokens\":7}}");
        assertEquals(10, openAi.getInputTokens());
        assertEquals(7, openAi.getCachedTokens());
    }

    @Test
    void parseUsage_prefersExplicitCachedTokensWhenZero() {
        var usage = OpenCodeAgentEngine.parseUsage(
                "{\"inputTokens\":10,\"outputTokens\":2,\"cachedTokens\":0,\"cachedReadTokens\":8}");

        assertEquals(0, usage.getCachedTokens(), "显式 cachedTokens=0 不应被别名覆盖");
    }

    @Test
    void parseUsage_derivesInputFromTotalWhenOnlyTotalGiven() {
        var usage = OpenCodeAgentEngine.parseUsage(
                "{\"totalTokens\":100,\"outputTokens\":20,\"cachedReadTokens\":50}");

        assertEquals(80, usage.getInputTokens());
        assertEquals(20, usage.getOutputTokens());
        assertEquals(50, usage.getCachedTokens());
    }

    @Test
    void turnScript_extractsUsageFromNestedInfoAndSessionSnapshot() {
        String script = OpenCodeAgentEngine.turnScript();

        assertTrue(script.contains("usage_find"), script);
        assertTrue(script.contains("usage_tuple"), script);
        assertTrue(script.contains("usage_message_id"), script);
        assertTrue(script.contains("fetch_session_tokens"), script);
        assertTrue(script.contains("usage_baseline"), script);
        assertTrue(script.contains("emit_final_usage"), script);
        // 用量拿到即下发（失败也能保留已发生调用的 token），最终汇总复用同一函数
        assertTrue(script.contains("emit_usage"), script);
        assertTrue(script.contains("usage_total"), script);
        assertTrue(script.contains("session.usage.recorded"), script);
        assertTrue(script.contains("cachedTokens"), script);
    }

    @Test
    void awaitPrefetchWarmup_ignoresWarmedAndWaitsForPrepared() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        RedissonClient redisson = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBucket<String> prepared = mock(RBucket.class);
        @SuppressWarnings("unchecked")
        RBucket<String> prefetching = mock(RBucket.class);
        setField(engine, "redissonClient", redisson);

        AtomicInteger polls = new AtomicInteger();
        when(redisson.getBucket(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0, String.class);
            if (key.contains("prefetching:")) {
                return prefetching;
            }
            return prepared;
        });
        // 温池领取曾误写 warmed；await 不得因此提前放行
        when(prefetching.get()).thenReturn("1");
        when(prepared.get()).thenAnswer(invocation -> polls.incrementAndGet() >= 3 ? "instance-1|fp" : null);

        long start = System.currentTimeMillis();
        engine.awaitPrefetchWarmup("SES-1", new OpenCodeAgentEngine.TimingCtx("SES-1", "RUN-1"));

        assertTrue(System.currentTimeMillis() - start >= 180);
        assertTrue(polls.get() >= 3);
    }

    @Test
    void awaitPrefetchWarmup_returnsOnceWorkspacePrepared() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        RedissonClient redisson = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBucket<String> prepared = mock(RBucket.class);
        @SuppressWarnings("unchecked")
        RBucket<String> prefetching = mock(RBucket.class);
        setField(engine, "redissonClient", redisson);

        AtomicInteger polls = new AtomicInteger();
        when(redisson.getBucket(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0, String.class);
            if (key.contains("prefetching:")) {
                return prefetching;
            }
            return prepared;
        });
        when(prefetching.get()).thenReturn("1");
        when(prepared.get()).thenAnswer(invocation -> polls.incrementAndGet() >= 3 ? "instance-1|fp" : null);

        long start = System.currentTimeMillis();
        engine.awaitPrefetchWarmup("SES-2", new OpenCodeAgentEngine.TimingCtx("SES-2", "RUN-2"));

        assertTrue(System.currentTimeMillis() - start >= 180);
        assertTrue(polls.get() >= 3);
    }

    @Test
    void awaitPrefetchWarmup_skipsWhenAlreadyPrepared() throws Exception {
        OpenCodeAgentEngine engine = new OpenCodeAgentEngine();
        RedissonClient redisson = mock(RedissonClient.class);
        @SuppressWarnings("unchecked")
        RBucket<String> prepared = mock(RBucket.class);
        setField(engine, "redissonClient", redisson);
        when(redisson.getBucket(anyString())).thenAnswer(invocation -> prepared);
        when(prepared.get()).thenReturn("inst|fp");

        long start = System.currentTimeMillis();
        engine.awaitPrefetchWarmup("SES-3", new OpenCodeAgentEngine.TimingCtx("SES-3", "RUN-3"));
        assertTrue(System.currentTimeMillis() - start < 100);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
