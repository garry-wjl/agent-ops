package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import ink.garry.rd.agent.ws.client.agentrunner.StructuredInvokeVO;
import io.agentscope.core.model.ChatUsage;
import org.junit.jupiter.api.Test;

/**
 * 结构化响应用量映射：调用方依赖该字段做计费与统计。
 */
class OpenCodeStructuredUsageTest {

    @Test
    void mapsTokensIntoStructuredUsage() {
        ChatUsage usage = ChatUsage.builder().inputTokens(12).outputTokens(3).build();

        StructuredInvokeVO.Usage mapped = OpenCodeAgentEngine.toStructuredUsage(usage);

        assertEquals(12, mapped.getInputTokens());
        assertEquals(3, mapped.getOutputTokens());
        assertEquals(15, mapped.getTotalTokens());
    }

    @Test
    void missingUsageMapsToNull() {
        assertNull(OpenCodeAgentEngine.toStructuredUsage(null));
    }
}
