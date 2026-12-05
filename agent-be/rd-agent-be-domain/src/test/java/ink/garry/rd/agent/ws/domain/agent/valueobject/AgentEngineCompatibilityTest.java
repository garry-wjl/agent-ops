package ink.garry.rd.agent.ws.domain.agent.valueobject;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AgentEngineCompatibilityTest {

    @Test
    void blankEngine_isDefault() {
        ConfigSnapshot snapshot = new ConfigSnapshot();
        assertEquals(AgentEngine.DEFAULT, snapshot.engineOrDefault());
        assertNull(snapshot.profileOrDefault());
    }

    @Test
    void legacyOpenCode_mapsToAcp() {
        assertEquals(AgentEngine.ACP, AgentEngine.fromLegacy("OPENCODE"));
        assertEquals(AgentEngine.ACP, AgentEngine.fromLegacy(" opencode "));
        assertTrue(AgentEngine.isLegacyOpenCode("OPENCODE"));
    }

    @Test
    void unknownEngine_degradesToDefaultWithoutThrowing() {
        assertEquals(AgentEngine.DEFAULT, AgentEngine.fromLegacy("NOT_A_ENGINE"));
    }

    @Test
    void acpWithoutProfile_fallsBackToOpenCode() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.ACP)
                .build();
        assertEquals(AcpEngineProfile.OPENCODE, snapshot.profileOrDefault());
    }

    @Test
    void normalizeEngine_fillsProfileAndClearsForDefault() {
        ConfigSnapshot acp = ConfigSnapshot.builder().engine(AgentEngine.ACP).build();
        acp.normalizeEngine();
        assertEquals(AcpEngineProfile.OPENCODE, acp.getEngineProfile());

        ConfigSnapshot plain = ConfigSnapshot.builder().engine(AgentEngine.DEFAULT)
                .engineProfile(AcpEngineProfile.OPENCODE).build();
        plain.normalizeEngine();
        assertNull(plain.getEngineProfile());
    }

    @Test
    void openCode_rejectsStructuredOutputWithForm() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.ACP)
                .engineProfile(AcpEngineProfile.OPENCODE)
                .enableStructuredOutput(true)
                .enableUserFormInput(true)
                .build();
        assertThrows(IllegalArgumentException.class, snapshot::ensureEngineCompatible);
    }

    @Test
    void openCode_allowsThinkingWithStructuredOutput() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.ACP)
                .engineProfile(AcpEngineProfile.OPENCODE)
                .enableStructuredOutput(true)
                .enableThinking(true)
                .build();
        assertDoesNotThrow(snapshot::ensureEngineCompatible);
    }

    @Test
    void codeBuddy_rejectsStructuredOutputBecauseOnlyPromptConstrained() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.ACP)
                .engineProfile(AcpEngineProfile.CODEBUDDY)
                .enableStructuredOutput(true)
                .build();
        assertThrows(IllegalArgumentException.class, snapshot::ensureEngineCompatible);
    }

    @Test
    void codeBuddy_rejectsFormInputBecausePermissionOnly() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.ACP)
                .engineProfile(AcpEngineProfile.CODEBUDDY)
                .enableUserFormInput(true)
                .build();
        assertThrows(IllegalArgumentException.class, snapshot::ensureEngineCompatible);
    }

    @Test
    void defaultEngine_keepsLegacyBehaviour() {
        ConfigSnapshot snapshot = ConfigSnapshot.builder()
                .engine(AgentEngine.DEFAULT)
                .enableStructuredOutput(true)
                .enableUserFormInput(true)
                .build();
        assertDoesNotThrow(snapshot::ensureEngineCompatible);
    }

    @Test
    void capabilityCatalog_openCodeIsNativeWithForm() {
        EngineCapability capability = EngineCapabilityCatalog.of(
                AgentEngine.ACP, AcpEngineProfile.OPENCODE);
        assertTrue(capability.structuredOutputSupported());
        assertTrue(capability.userFormSupported());
        assertEquals(EngineCapability.ResumeLevel.LOAD_AND_RESUME, capability.getSessionResume());
    }

    @Test
    void capabilityCatalog_unknownProfileIsConservative() {
        EngineCapability capability = EngineCapabilityCatalog.of(
                AgentEngine.ACP, AcpEngineProfile.QWEN_CODE);
        assertFalse(capability.structuredOutputSupported());
        assertFalse(capability.userFormSupported());
    }
}
