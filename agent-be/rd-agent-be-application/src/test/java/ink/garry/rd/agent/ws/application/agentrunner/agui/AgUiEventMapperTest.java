package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ink.garry.rd.agent.ws.application.agentrunner.run.AgentRunStreamEvent;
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

        List<ObjectNode> second = m.map(ev("", reasoning("m1", "llo", true)));
        assertEquals(List.of("TEXT_MESSAGE_CONTENT", "TEXT_MESSAGE_END"), types(second));

        List<ObjectNode> done = m.map(ev("run_finished", "{\"runId\":\"R1\",\"status\":\"DONE\"}"));
        assertEquals(List.of("RUN_FINISHED"), types(done));
        assertEquals("success", done.get(0).path("outcome").path("type").asText());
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
        assertEquals(List.of("RUN_STARTED", "RUN_FINISHED"), types(out));
        assertEquals("TH1", out.get(0).get("threadId").asText());
        assertEquals("R1", out.get(0).get("runId").asText());
        assertEquals("R1", out.get(1).get("runId").asText());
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
        assertEquals(List.of("CUSTOM"), types(sandbox));
        assertEquals("agentops.sandbox_status", sandbox.get(0).get("name").asText());

        List<ObjectNode> form = m.map(ev("user_input.required", "{\"replyId\":\"r1\"}"));
        assertEquals("agentops.user_input_required", form.get(0).get("name").asText());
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
