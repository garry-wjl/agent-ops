package ink.garry.rd.agent.ws.application.agentrunner.engine;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenCodeQuestionFormsTest {

    @Test
    void toForm_mapsOpenCodeFormInfo() {
        Map<String, Object> oc = Map.of(
                "id", "frm_1",
                "sessionID", "ses_1",
                "title", "Questions",
                "fields", List.of(
                        Map.of(
                                "key", "q0",
                                "title", "目标环境",
                                "type", "string",
                                "options", List.of(
                                        Map.of("value", "prod", "label", "prod"),
                                        Map.of("value", "stag", "label", "stag"))),
                        Map.of(
                                "key", "q1",
                                "title", "README",
                                "type", "multiselect",
                                "options", List.of("是", "否")),
                        Map.of(
                                "key", "note",
                                "title", "备注",
                                "type", "string")));

        Map<String, Object> form = OpenCodeQuestionForms.toForm(oc);
        assertEquals("Questions", form.get("title"));
        assertEquals("frm_1", OpenCodeQuestionForms.formIdOf(form));
        assertEquals("ses_1", OpenCodeQuestionForms.sessionIdOf(form));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fields = (List<Map<String, Object>>) form.get("fields");
        assertEquals(3, fields.size());
        assertEquals("enum", fields.get(0).get("type"));
        assertEquals("multi_enum", fields.get(1).get("type"));
        assertEquals("string", fields.get(2).get("type"));
        assertEquals("q0", fields.get(0).get("name"));
    }

    @Test
    void toAnswer_keepsFieldKeys() {
        Map<String, Object> form = OpenCodeQuestionForms.toForm(Map.of(
                "id", "frm_1",
                "sessionID", "ses_1",
                "title", "Q",
                "fields", List.of(
                        Map.of("key", "q0", "title", "环境", "type", "string",
                                "options", List.of(Map.of("value", "prod", "label", "prod"))),
                        Map.of("key", "q1", "title", "README", "type", "string"))));

        Map<String, Object> answer = OpenCodeQuestionForms.toAnswer(form, Map.of(
                "q0", "prod",
                "q1", "是"));
        assertEquals(Map.of("q0", "prod", "q1", "是"), answer);
    }

    @Test
    void pythonRepr_escapesTripleQuotes() {
        String repr = OpenCodeAgentEngine.pythonRepr("a'''b");
        assertTrue(repr.startsWith("'''"));
        assertTrue(repr.endsWith("'''"));
        assertTrue(repr.contains("\\'\\'\\'"));
    }
}
