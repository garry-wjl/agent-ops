package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AG-UI 事件翻译单测。
 */
class AgUiEventMapperTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void mapsTextLifecycle() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, "TH1", null);
        List<ObjectNode> start = m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        assertEquals(List.of("RUN_STARTED"), types(start));
        assertEquals("TH1", start.get(0).get("threadId").asText());
        assertEquals("R1", start.get(0).get("runId").asText());

        List<ObjectNode> first = m.map(ev("", reasoning("m1", "he", false)));
        assertEquals(List.of("TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT"), types(first));
        assertEquals("m1", first.get(0).get("messageId").asText());
        assertEquals("he", first.get(1).get("delta").asText());

        List<ObjectNode> second = m.map(ev("", reasoning("m1", "llo", false)));
        assertEquals(List.of("TEXT_MESSAGE_CONTENT"), types(second));

        // 引擎收尾用 isLast 重放整条消息：只收口，不重复追加
        List<ObjectNode> replay = m.map(ev("", reasoning("m1", "hello", true)));
        assertEquals(List.of("TEXT_MESSAGE_END"), types(replay));

        List<ObjectNode> done = m.map(ev("run_finished", "{\"runId\":\"R1\",\"status\":\"DONE\"}"));
        assertEquals(List.of("STATE_DELTA", "RUN_FINISHED"), types(done));
        assertEquals("success", done.get(1).path("outcome").path("type").asText());
    }

    @Test
    void dropsReplayedFullText() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        List<ObjectNode> first = m.map(ev("", reasoning("m1", "AGUI_OK", false)));
        assertEquals(List.of("TEXT_MESSAGE_START", "TEXT_MESSAGE_CONTENT"), types(first));

        List<ObjectNode> replay = m.map(ev("", reasoning("m1", "AGUI_OK", true)));
        assertEquals(List.of("TEXT_MESSAGE_END"), types(replay));
    }

    @Test
    void synthesizesRunStartedOnResumeFinish() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, "TH1", null, "R1");
        List<ObjectNode> out = m.map(ev("run_finished", "{\"status\":\"DONE\"}"));
        assertEquals(List.of("RUN_STARTED", "STATE_DELTA", "RUN_FINISHED"), types(out));
        assertEquals("TH1", out.get(0).get("threadId").asText());
        assertEquals("R1", out.get(0).get("runId").asText());
        assertEquals("R1", out.get(2).get("runId").asText());
    }

    @Test
    void emitsMessagesSnapshotAtStart() {
        AgUiRunInput.Message message = new AgUiRunInput.Message();
        message.setId("m1");
        message.setRole("user");
        message.setContent("hi");
        AgUiEventMapper m = new AgUiEventMapper(mapper, "TH1", null, null, List.of(message));
        List<ObjectNode> out = m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        assertEquals(List.of("RUN_STARTED", "MESSAGES_SNAPSHOT"), types(out));
        assertEquals("hi", out.get(1).path("messages").get(0).path("content").asText());
    }

    @Test
    void dropsReplayedToolCall() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        String call = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"search\",\"input\":{}}]}}";
        List<ObjectNode> first = m.map(ev("", call));
        assertEquals(List.of("TOOL_CALL_START", "TOOL_CALL_ARGS", "TOOL_CALL_END"), types(first));
        List<ObjectNode> replay = m.map(ev("", call));
        assertTrue(replay.isEmpty());
    }

    @Test
    void mapsSubagentToolLifecycle() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        String call = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"task\","
                + "\"input\":{\"subagent_type\":\"explore\"}}]}}";
        List<ObjectNode> started = m.map(ev("", call));
        assertEquals(List.of("SUBAGENT_STARTED", "STATE_DELTA", "TOOL_CALL_START",
                "TOOL_CALL_ARGS", "TOOL_CALL_END"), types(started));
        assertEquals("c1", started.get(0).get("subagentRunId").asText());
        assertEquals("explore", started.get(0).get("name").asText());
        assertEquals("c1", started.get(3).get("subagentRunId").asText());

        String result = "{\"type\":\"TOOL_RESULT\",\"message\":{\"id\":\"m2\",\"content\":["
                + "{\"type\":\"tool_result\",\"id\":\"c1\",\"output\":[{\"type\":\"text\",\"text\":\"done\"}]}]}}";
        List<ObjectNode> finished = m.map(ev("", result));
        assertEquals(List.of("TOOL_CALL_RESULT", "SUBAGENT_FINISHED", "STATE_DELTA"), types(finished));
        assertEquals("c1", finished.get(1).get("subagentRunId").asText());
    }

    @Test
    void bindsChildSessionAndDetachesAtRunEnd() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        String call = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"subagent\","
                + "\"input\":{\"agent\":\"general\",\"description\":\"demo\"}}]}}";
        m.map(ev("", call));

        String background = "{\"type\":\"TOOL_RESULT\",\"message\":{\"id\":\"m2\",\"content\":["
                + "{\"type\":\"tool_result\",\"id\":\"c1\",\"output\":[{\"type\":\"text\","
                + "\"text\":\"The subagent is working in the background (sessionID: ses_child1)\"}]}]}}";
        List<ObjectNode> bound = m.map(ev("", background));
        assertEquals(List.of("TOOL_CALL_RESULT", "STATE_DELTA"), types(bound));
        assertEquals("ses_child1",
                bound.get(1).path("delta").get(0).path("value").path("sessionId").asText());

        String childText = "{\"type\":\"REASONING\",\"message\":{\"id\":\"child-msg\","
                + "\"metadata\":{\"agentops.subagent.sessionId\":\"ses_child1\"},"
                + "\"content\":[{\"type\":\"text\",\"text\":\"SUBAGENT_RAW_OK\"}]},\"isLast\":true}";
        List<ObjectNode> child = m.map(ev("", childText));
        assertTrue(child.stream().noneMatch(e -> "SUBAGENT_STARTED".equals(e.get("type").asText())),
                "已绑定的 child session 不应重复发 SUBAGENT_STARTED");
        ObjectNode childContent = child.stream()
                .filter(e -> "TEXT_MESSAGE_CONTENT".equals(e.get("type").asText()))
                .findFirst().orElseThrow();
        assertEquals("c1", childContent.get("subagentRunId").asText());
        assertEquals("SUBAGENT_RAW_OK", childContent.get("delta").asText());

        List<ObjectNode> end = m.map(ev("run_finished", "{\"status\":\"DONE\"}"));
        assertTrue(end.stream().anyMatch(e -> "CUSTOM".equals(e.get("type").asText())
                && "agentops.subagent_detached".equals(e.get("name").asText())));
        assertTrue(end.stream().noneMatch(e -> "SUBAGENT_FINISHED".equals(e.get("type").asText())));
    }

    @Test
    void mapsThinkingToReasoningEvents() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        String json = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"plan\"}]},\"isLast\":true}";
        List<ObjectNode> events = m.map(ev("", json));
        assertEquals(List.of("REASONING_START", "REASONING_MESSAGE_START",
                "REASONING_MESSAGE_CONTENT", "REASONING_MESSAGE_END", "REASONING_END"), types(events));
        assertEquals("m1-reasoning", events.get(0).get("messageId").asText());
    }

    @Test
    void mapsToolCallAndResult() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        String call = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"tool_use\",\"id\":\"c1\",\"name\":\"weather\",\"input\":{\"city\":\"sz\"}}]}}";
        List<ObjectNode> tool = m.map(ev("", call));
        assertEquals(List.of("TOOL_CALL_START", "TOOL_CALL_ARGS", "TOOL_CALL_END"), types(tool));
        assertEquals("c1", tool.get(0).get("toolCallId").asText());
        assertEquals("weather", tool.get(0).get("toolCallName").asText());
        assertEquals("{\"city\":\"sz\"}", tool.get(1).get("delta").asText());

        String result = "{\"type\":\"TOOL_RESULT\",\"message\":{\"id\":\"m2\",\"content\":["
                + "{\"type\":\"tool_result\",\"id\":\"c1\",\"output\":[{\"type\":\"text\",\"text\":\"24C\"}]}]}}";
        List<ObjectNode> mapped = m.map(ev("", result));
        assertEquals(List.of("TOOL_CALL_RESULT"), types(mapped));
        assertEquals("c1", mapped.get(0).get("toolCallId").asText());
        assertEquals("tool", mapped.get(0).get("role").asText());
    }

    @Test
    void mapsExtensionsToCustomEvents() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        List<ObjectNode> sandbox = m.map(ev("Sandbox.Status", "{\"phase\":\"READY\"}"));
        assertEquals(List.of("CUSTOM", "STATE_DELTA"), types(sandbox));
        assertEquals("agentops.sandbox_status", sandbox.get(0).get("name").asText());
        assertEquals("add", sandbox.get(1).path("delta").get(0).path("op").asText());

        List<ObjectNode> form = m.map(ev("user_input.required",
                "{\"requestId\":\"req1\",\"replyId\":\"rep1\",\"form\":{\"title\":\"填写\"}}"));
        assertTrue(types(form).contains("CUSTOM"));
        ObjectNode interrupt = (ObjectNode) form.stream()
                .filter(e -> "RUN_FINISHED".equals(e.get("type").asText()))
                .findFirst().orElseThrow();
        assertEquals("interrupt", interrupt.path("outcome").path("type").asText());
        assertEquals("req1", interrupt.path("outcome").path("interrupts").get(0).get("id").asText());
        assertTrue(m.isInterrupted());
    }

    @Test
    void mapsFailureAndAbnormalEnd() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        List<ObjectNode> failed = m.map(ev("run_finished", "{\"status\":\"FAILED\"}"));
        assertEquals(List.of("RUN_ERROR"), types(failed));

        AgUiEventMapper aborted = new AgUiEventMapper(mapper, null, null);
        aborted.map(ev("run_started", "{\"runId\":\"R2\",\"sessionNum\":\"S2\"}"));
        List<ObjectNode> tail = aborted.finish();
        assertEquals(List.of("RUN_ERROR"), types(tail));
        assertEquals("RUN_ABORTED", tail.get(0).get("code").asText());
        assertTrue(aborted.finish().isEmpty());
    }

    @Test
    void echoesStateSnapshot() {
        ObjectMapper json = new ObjectMapper();
        AgUiEventMapper m = new AgUiEventMapper(json, "TH1", json.createObjectNode().put("k", "v"));
        List<ObjectNode> events = m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        assertEquals(List.of("RUN_STARTED", "STATE_SNAPSHOT"), types(events));
        assertEquals("v", events.get(1).path("snapshot").path("k").asText());
    }

    @Test
    void keepStreamOnInterruptForDebugConsole() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, "SES1", null, null, null, true);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"SES1\"}"));

        List<ObjectNode> halted = m.map(ev("user_input.required",
                "{\"requestId\":\"req1\",\"replyId\":\"rep1\",\"runId\":\"R1\","
                        + "\"sessionNum\":\"SES1\",\"form\":{\"title\":\"填写\"}}"));
        assertEquals(List.of("CUSTOM", "STATE_SNAPSHOT", "MESSAGES_SNAPSHOT"), types(halted));
        assertEquals("agentops.user_input_required", halted.get(0).get("name").asText());
        assertTrue(m.isInterrupted());

        List<ObjectNode> accepted = m.map(ev("user_input.accepted", "{\"requestId\":\"req1\"}"));
        assertEquals(List.of("CUSTOM"), types(accepted));
        assertEquals("agentops.user_input_accepted", accepted.get(0).get("name").asText());

        List<ObjectNode> done = m.map(ev("run_finished", "{\"runId\":\"R1\",\"status\":\"DONE\"}"));
        assertEquals(List.of("STATE_DELTA", "RUN_FINISHED"), types(done));
        assertEquals("success", done.get(1).path("outcome").path("type").asText());
    }

    @Test
    void skipsAggregateReplayOfStreamedMessage() {
        AgUiEventMapper m = new AgUiEventMapper(mapper, null, null);
        m.map(ev("run_started", "{\"runId\":\"R1\",\"sessionNum\":\"S1\"}"));
        m.map(ev("", reasoning("m1", "he", false)));
        m.map(ev("", reasoning("m1", "llo", false)));
        String snapshot = "{\"type\":\"REASONING\",\"message\":{\"id\":\"m1\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"he\"},{\"type\":\"text\",\"text\":\"llo\"}]},"
                + "\"isLast\":true}";
        List<ObjectNode> replay = m.map(ev("", snapshot));
        assertEquals(List.of("TEXT_MESSAGE_END"), types(replay));
    }

    private static String reasoning(String messageId, String text, boolean last) {
        return "{\"type\":\"REASONING\",\"message\":{\"id\":\"" + messageId + "\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"" + text + "\"}]},\"isLast\":" + last + "}";
    }

    private static AgentRunStreamEvent ev(String name, String data) {
        return AgentRunStreamEvent.builder().event(name).data(data).build();
    }

    private static List<String> types(List<ObjectNode> events) {
        return events.stream().map(e -> e.get("type").asText()).toList();
    }
}
