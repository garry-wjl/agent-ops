package ink.garry.rd.agent.ws.domain.agent.valueobject;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class AgentEngineCompatibilityTest {

    @Test
    void blankEngine_isDefault() {
        ConfigSnapshot snapshot = new ConfigSnapshot();
        assertEquals(AgentEngine.DEFAULT, snapshot.engineOrDefault());
    }

    @Test
    void openCode_rejectsStructuredOutputWithForm() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.OPENCODE)
                .enableStructuredOutput(true)
                .enableUserFormInput(true)
                .build();
        assertThrows(IllegalArgumentException.class, snapshot::ensureEngineCompatible);
    }

    @Test
    void openCode_allowsThinkingWithStructuredOutput() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.OPENCODE)
                .enableStructuredOutput(true)
                .enableThinking(true)
                .build();
        assertDoesNotThrow(snapshot::ensureEngineCompatible);
    }
}
