package ink.garry.rd.agent.ws.application.debugconsole;

import ink.garry.rd.agent.ws.domain.session.valueobject.AssistantSegment;
import ink.garry.rd.agent.ws.domain.session.valueobject.StepChain;
import io.agentscope.core.agent.Event;
import io.agentscope.core.agent.EventType;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenCode 增量帧（带 {@code agentops.engine=opencode} 标记）在 SegmentAccumulator 中
 * 应按到达顺序累积 tool_use，并在 tool_result 到达时回填；最终同 id 快照被跳过。
 */
class SegmentAccumulatorOpenCodeToolTest {

    private static final String ENGINE_KEY = "agentops.engine";
    private static final String ENGINE_OPENCODE = "opencode";
    private static final String MSG_ID = "reply-1";

    @Test
    void accumulatesTextToolAndResultInOrder() {
        SegmentAccumulator acc = new SegmentAccumulator();

        acc.accept(reasoning(false, TextBlock.builder().text("hello ").build()));
        acc.accept(reasoning(false, ToolUseBlock.builder()
                .id("call-1").name("bash").input(Map.of("command", "ls")).build()));
        acc.accept(new Event(EventType.TOOL_RESULT, Msg.builder()
                .id(MSG_ID).role(MsgRole.TOOL)
                .content(List.<io.agentscope.core.message.ContentBlock>of(
                        ToolResultBlock.builder()
                                .id("call-1").name("bash")
                                .output(List.of(TextBlock.builder().text("ok").build()))
                                .state(ToolResultState.SUCCESS)
                                .build()))
                .metadata(Map.of(ENGINE_KEY, ENGINE_OPENCODE))
                .build(), true));
        acc.accept(reasoning(false, TextBlock.builder().text("done").build()));
        // 最终聚合快照：同 id，应被跳过，不产生重复
        acc.accept(new Event(EventType.REASONING, Msg.builder()
                .id(MSG_ID).role(MsgRole.ASSISTANT)
                .content(List.of(
                        TextBlock.builder().text("hello ").build(),
                        ToolUseBlock.builder().id("call-1").name("bash").input(Map.of("command", "ls")).build(),
                        TextBlock.builder().text("done").build()))
                .metadata(Map.of(ENGINE_KEY, ENGINE_OPENCODE))
                .build(), true));

        List<AssistantSegment> segments = acc.getSegments();
        assertEquals(3, segments.size(), "text/tool_use/text 应各一段且无重复");
        assertEquals("text", segments.get(0).getKind());
        assertEquals("hello ", segments.get(0).getText());
        AssistantSegment tool = segments.get(1);
        assertEquals("tool_use", tool.getKind());
        assertEquals("call-1", tool.getToolCallId());
        assertEquals("bash", tool.getToolName());
        assertEquals("ok", tool.getOutput());
        assertEquals("success", tool.getStatus());
        assertNotNull(tool.getLatencyMs());
        assertEquals("text", segments.get(2).getKind());
        assertEquals("done", segments.get(2).getText());

        StepChain chain = acc.toStepChain();
        assertEquals(1, chain.getSteps().size());
        assertEquals("call-1", chain.getSteps().get(0).getStepId());
        assertTrue("success".equals(chain.getSteps().get(0).getStatus()));
    }

    private static Event reasoning(boolean last, io.agentscope.core.message.ContentBlock block) {
        return new Event(EventType.REASONING, Msg.builder()
                .id(MSG_ID).role(MsgRole.ASSISTANT)
                .content(List.of(block))
                .metadata(Map.of(ENGINE_KEY, ENGINE_OPENCODE))
                .build(), last);
    }
}
