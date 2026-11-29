package ink.garry.rd.agent.ws.domain.sandbox.valueobject;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class UserSessionWorkspaceTest {

    @Test
    void subPath_joinsWorkspaceUserSession() {
        assertEquals("WS1/u1/SES1", UserSessionWorkspace.subPath("WS1", "u1", "SES1"));
    }

    @Test
    void subPath_rejectsTraversal() {
        assertThrows(IllegalArgumentException.class,
                () -> UserSessionWorkspace.subPath("WS1", "../u", "SES1"));
    }
}
