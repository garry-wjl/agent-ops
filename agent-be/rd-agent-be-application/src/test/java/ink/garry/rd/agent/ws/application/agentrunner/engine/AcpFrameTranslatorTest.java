package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import io.agentscope.core.agent.EventType;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * ACP 帧翻译：文本累积、工具调用与结束快照。
 */
class AcpFrameTranslatorTest {

    @Test
    void textChunksAccumulateIntoFinalResult() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        translator.onLine("FRAME\tM\t{\"text\":\"he\"}");
        translator.onLine("FRAME\tM\t{\"text\":\"llo\"}");

        List<AgentInvokeFrame> end = translator.onEnd();
        assertEquals("hello", translator.text());
        assertEquals(2, end.size());
        assertTrue(end.get(0).getAgentEvent().isLast());
        assertEquals(EventType.REASONING, end.get(0).getAgentEvent().getType());
        assertEquals(EventType.AGENT_RESULT, end.get(1).getAgentEvent().getType());
    }

    @Test
    void thinkingChunkProducesThoughtFrame() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        List<AgentInvokeFrame> frames = translator.onLine("FRAME\tT\t{\"text\":\"think\"}");
        assertEquals(1, frames.size());
        assertEquals(EventType.REASONING, frames.get(0).getAgentEvent().getType());
    }

    @Test
    void endFrameCarriesUsageIntoResult() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        translator.onLine("FRAME\tM\t{\"text\":\"ok\"}");
        translator.onLine("END\t{\"stopReason\":\"end_turn\",\"usage\":{\"inputTokens\":12,\"outputTokens\":3}}");

        List<AgentInvokeFrame> end = translator.onEnd();
        assertTrue(OpenCodeAgentEngine.parseUsage("{\"inputTokens\":12,\"outputTokens\":3}") != null,
                "parseUsage 应能解析 tokens");
        assertTrue(end.get(0).getAgentEvent().getMessage().getChatUsage() != null,
                "REASONING 末帧应携带用量，与默认引擎一致");
        assertTrue(end.get(1).getAgentEvent().getMessage().getChatUsage() != null,
                "AGENT_RESULT 应携带用量，metadata=" + end.get(1).getAgentEvent().getMessage().getMetadata());
        assertTrue(end.get(1).getAgentEvent().getMessage().getUsage() != null,
                "对外 SSE 依赖 message.usage，不能只写 metadata");
    }

    @Test
    void toolCallThenCompletionProducesTwoFrames() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        List<AgentInvokeFrame> started = translator.onLine(
                "FRAME\tC\t{\"toolCallId\":\"t1\",\"title\":\"bash\",\"status\":\"running\",\"rawInput\":{}}");
        assertEquals(1, started.size());
        assertEquals(EventType.REASONING, started.get(0).getAgentEvent().getType());

        List<AgentInvokeFrame> completed = translator.onLine(
                "FRAME\tC\t{\"toolCallId\":\"t1\",\"title\":\"bash\",\"status\":\"completed\",\"rawOutput\":\"ok\"}");
        assertEquals(1, completed.size());
        assertEquals(EventType.TOOL_RESULT, completed.get(0).getAgentEvent().getType());
    }

    @Test
    void childSessionEventsCarrySubagentMetadataAndSkipParentAggregate() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        List<AgentInvokeFrame> frames = translator.onLine(
                "FRAME\tM\t{\"text\":\"child\",\"messageId\":\"m-child\","
                        + "\"_meta\":{\"opencode/child-session\":{\"id\":\"ses_child\",\"parentID\":\"ses_parent\"}}}");
        assertEquals(1, frames.size());
        var message = frames.get(0).getAgentEvent().getMessage();
        assertEquals("m-child", message.getId());
        assertEquals("ses_child", message.getMetadata().get("agentops.subagent.sessionId"));
        assertEquals("ses_parent", message.getMetadata().get("agentops.subagent.parentSessionId"));
        assertEquals("", translator.text(), "子 Agent 文本不应并入父 Agent 聚合结果");
    }

    @Test
    void toolCompletionFallsBackToContentArrayOutput() {
        AcpFrameTranslator translator = new AcpFrameTranslator("demo");
        List<AgentInvokeFrame> completed = translator.onLine(
                "FRAME\tC\t{\"toolCallId\":\"t1\",\"title\":\"subagent\",\"status\":\"completed\","
                        + "\"content\":[{\"type\":\"content\",\"content\":{\"type\":\"text\","
                        + "\"text\":\"sessionID: ses_child1\"}}]}");
        assertEquals(1, completed.size());
        var msg = completed.get(0).getAgentEvent().getMessage();
        var result = (io.agentscope.core.message.ToolResultBlock) msg.getContent().get(0);
        var output = (io.agentscope.core.message.TextBlock) result.getOutput().get(0);
        assertEquals("sessionID: ses_child1", output.getText());
    }
}
