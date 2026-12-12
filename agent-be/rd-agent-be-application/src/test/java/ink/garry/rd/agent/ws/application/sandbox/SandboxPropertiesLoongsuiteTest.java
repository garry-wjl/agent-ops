package ink.garry.rd.agent.ws.application.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * LoongSuite 运行时凭证只以环境变量形式叠加到沙箱执行环境。
 */
class SandboxPropertiesLoongsuiteTest {

    @Test
    @DisplayName("默认关闭时不注入任何凭证")
    void loongsuiteEnv_disabledByDefault() {
        SandboxProperties properties = new SandboxProperties();

        assertFalse(properties.getLoongsuite().isEnabled());
        assertTrue(properties.loongsuiteEnv().isEmpty());
        assertTrue(properties.withLoongsuiteEnv(Map.of("A", "1")).containsKey("A"));
    }

    @Test
    @DisplayName("启用后映射 SLS API Key 与 CMS License Key")
    void loongsuiteEnv_mapsConfiguredCredentials() {
        SandboxProperties properties = new SandboxProperties();
        properties.getLoongsuite().setEnabled(true);
        properties.getLoongsuite().setSlsApiKey("sls-key");
        properties.getLoongsuite().setCmsLicenseKey("cms-key");

        assertEquals(Map.of(
                "LOONGSUITE_SLS_API_KEY", "sls-key",
                "LOONGSUITE_PILOT_CMS_LICENSE_KEY", "cms-key"), properties.loongsuiteEnv());
    }

    @Test
    @DisplayName("toString 不输出 LoongSuite 凭证")
    void toString_excludesCredentials() {
        SandboxProperties properties = new SandboxProperties();
        properties.getLoongsuite().setEnabled(true);
        properties.getLoongsuite().setSlsApiKey("sls-secret");
        properties.getLoongsuite().setCmsLicenseKey("cms-secret");

        String text = properties.toString();

        assertFalse(text.contains("sls-secret"));
        assertFalse(text.contains("cms-secret"));
    }

    @Test
    @DisplayName("叠加凭证不修改调用方的原始环境")
    void withLoongsuiteEnv_doesNotMutateOriginal() {
        SandboxProperties properties = new SandboxProperties();
        properties.getLoongsuite().setEnabled(true);
        properties.getLoongsuite().setSlsApiKey("sls-key");
        Map<String, String> original = new LinkedHashMap<>();
        original.put("AGENTOPS_SESSION_NUM", "s1");

        Map<String, String> merged = properties.withLoongsuiteEnv(original);

        assertEquals(Map.of("AGENTOPS_SESSION_NUM", "s1"), original);
        assertEquals("sls-key", merged.get("LOONGSUITE_SLS_API_KEY"));
        assertEquals("s1", merged.get("AGENTOPS_SESSION_NUM"));
    }
}
