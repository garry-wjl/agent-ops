package ink.garry.rd.agent.ws.application.agentrunner.agui;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.client.agent.agui.AgUiRunInput;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AG-UI 请求归一化单测。
 */
class AgUiInputExtractorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsTextContextAndAttachments() throws Exception {
        String json = "{\"threadId\":\"uuid-1\",\"runId\":\"r1\",\"messages\":["
                + "{\"id\":\"m1\",\"role\":\"user\",\"content\":[{\"type\":\"text\",\"text\":\"hi \"},"
                + "{\"type\":\"text\",\"text\":\"there\"}]}],"
                + "\"context\":[{\"description\":\"orderId\",\"value\":\"A1\"}],"
                + "\"forwardedProps\":{\"operatorId\":\"u1\","
                + "\"attachments\":[{\"fileId\":\"F1\",\"name\":\"a.txt\"}]}}";
        AgUiRunInput input = mapper.readValue(json, AgUiRunInput.class);

        AgUiInputExtractor.Extracted extracted = AgUiInputExtractor.extract(input, mapper);

        assertEquals("hi there", extracted.text());
        assertEquals("A1", extracted.context().get("orderId"));
        assertEquals("u1", extracted.operatorId());
        assertEquals(1, extracted.attachments().size());
        assertEquals("F1", extracted.attachments().get(0).getFileId());
        assertFalse(extracted.resume());
    }

    @Test
    void resumeByLastEventIdWithoutInput() throws Exception {
        String json = "{\"threadId\":\"SES1\",\"forwardedProps\":{\"lastEventId\":\"RUN1:3\"}}";
        AgUiRunInput input = mapper.readValue(json, AgUiRunInput.class);

        AgUiInputExtractor.Extracted extracted = AgUiInputExtractor.extract(input, mapper);

        assertTrue(extracted.resume());
        assertEquals("RUN1:3", extracted.lastEventId());
    }

    @Test
    void rejectsBlankInput() throws Exception {
        AgUiRunInput input = mapper.readValue("{\"threadId\":\"t1\",\"messages\":[]}", AgUiRunInput.class);
        assertThrows(BusinessException.class, () -> AgUiInputExtractor.extract(input, mapper));
    }
}
