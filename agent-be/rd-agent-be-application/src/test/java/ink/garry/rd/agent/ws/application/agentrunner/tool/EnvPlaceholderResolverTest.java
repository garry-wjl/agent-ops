package ink.garry.rd.agent.ws.application.agentrunner.tool;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EnvPlaceholderResolverTest {

    @Test
    void resolve_shouldReplaceKnownAndBlankUnknown() {
        Map<String, String> env = Map.of("TOKEN", "abc");
        assertEquals("Bearer abc", EnvPlaceholderResolver.resolve("Bearer {env:TOKEN}", env));
        assertEquals("", EnvPlaceholderResolver.resolve("{env:MISSING}", env));
        assertEquals("Bearer ", EnvPlaceholderResolver.resolve("Bearer {env:MISSING}", env));
    }

    @Test
    void resolve_shouldKeepNonPlaceholderText() {
        assertEquals("plain", EnvPlaceholderResolver.resolve("plain", Map.of()));
        assertNull(EnvPlaceholderResolver.resolve(null, Map.of()));
    }

    @Test
    void resolve_shouldSupportShellStyleSyntax() {
        assertEquals("a abc", EnvPlaceholderResolver.resolve("a ${env:TOKEN}", Map.of("TOKEN", "abc")));
    }

    @Test
    void resolve_shouldTreatDollarAndBackslashLiterally() {
        assertEquals("$1 \\n", EnvPlaceholderResolver.resolve("{env:V}", Map.of("V", "$1 \\n")));
    }

    @Test
    void resolveJson_shouldEscapeValue() {
        String json = "{\"name\":\"{env:NAME}\"}";
        String resolved = EnvPlaceholderResolver.resolveJson(json, Map.of("NAME", "a\"b\\c"));
        assertEquals("{\"name\":\"a\\\"b\\\\c\"}", resolved);
    }
}
