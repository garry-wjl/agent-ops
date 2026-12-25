package ink.garry.rd.agent.ws.domain.agent.valueobject;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OpenCodeContextConfigTest {

    @Test
    void normalize_nullOrEmptyReturnsNull() {
        assertNull(OpenCodeContextConfig.normalize(null));
        assertNull(OpenCodeContextConfig.normalize(OpenCodeContextConfig.builder().build()));
    }

    @Test
    void effectiveInputWindow_usesDefaultsAndMin() {
        assertEquals(200_000, OpenCodeContextConfig.effectiveInputWindowTokens(null, null));
        assertEquals(100_000, OpenCodeContextConfig.effectiveInputWindowTokens(null, 100_000));
        assertEquals(300_000, OpenCodeContextConfig.effectiveInputWindowTokens(300_000, null));
        assertEquals(100_000, OpenCodeContextConfig.effectiveInputWindowTokens(300_000, 100_000));
        assertEquals(128_000, OpenCodeContextConfig.effectiveInputWindowTokens(128_000, 256_000));
    }

    @Test
    void normalize_validatesPositiveFieldsAndTriggerBelowWindow() {
        assertDoesNotThrow(() -> OpenCodeContextConfig.normalize(OpenCodeContextConfig.builder()
                .contextTokens(200_000)
                .inputTokens(100_000)
                .outputTokens(8_000)
                .compactionTriggerTokens(90_000)
                .build()));

        assertThrows(IllegalArgumentException.class, () -> OpenCodeContextConfig.normalize(
                OpenCodeContextConfig.builder().contextTokens(0).build()));
        assertThrows(IllegalArgumentException.class, () -> OpenCodeContextConfig.normalize(
                OpenCodeContextConfig.builder().inputTokens(-1).build()));
        assertThrows(IllegalArgumentException.class, () -> OpenCodeContextConfig.normalize(
                OpenCodeContextConfig.builder().outputTokens(0).build()));
        assertThrows(IllegalArgumentException.class, () -> OpenCodeContextConfig.normalize(
                OpenCodeContextConfig.builder().compactionTriggerTokens(200_000).build()));
        assertThrows(IllegalArgumentException.class, () -> OpenCodeContextConfig.normalize(
                OpenCodeContextConfig.builder()
                        .contextTokens(200_000)
                        .inputTokens(100_000)
                        .compactionTriggerTokens(100_000)
                        .build()));
    }
}
