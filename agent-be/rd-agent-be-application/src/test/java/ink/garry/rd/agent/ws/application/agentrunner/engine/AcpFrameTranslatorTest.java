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
}
