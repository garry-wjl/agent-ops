package ink.garry.rd.agent.ws.infra.sandbox.acs;

import com.fasterxml.jackson.databind.ObjectMapper;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地联调：连真实 Agent Sandbox 极速版（公网 E2B API，需 API Key）。
 * <pre>
 *   FAST_SANDBOX_LIVE_IT=true \\
 *   SANDBOX_API_KEY=$(cat /tmp/e2b-key) \\
 *   mvn -pl rd-agent-be-infra -Dtest=FastE2bSandboxLiveIT -Dsurefire.failIfNoSpecifiedTests=false test
 * </pre>
 */
class FastE2bSandboxLiveIT {

    @Test
    @Timeout(value = 3, unit = TimeUnit.MINUTES)
    void createMountExecWriteRenewKill() throws Exception {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("FAST_SANDBOX_LIVE_IT")),
                "set FAST_SANDBOX_LIVE_IT=true to run live fast sandbox IT");

        String apiKey = System.getenv("SANDBOX_API_KEY");
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "SANDBOX_API_KEY required");

        String domain = firstNonBlank(System.getenv("SANDBOX_DOMAIN"),
                "cn-shenzhen.sandbox.aliyuncs.com");
        String template = firstNonBlank(System.getenv("SANDBOX_OPENCODE_TEMPLATE"),
                "opencode-v242-20261212");
        String volume = firstNonBlank(System.getenv("SANDBOX_E2B_VOLUME_NAME"), "garry-oss-agent");
        String mountPath = firstNonBlank(System.getenv("SANDBOX_E2B_VOLUME_MOUNT_PATH"),
                "/home/user/workspace");

        SandboxProperties props = new SandboxProperties();
        props.setProvider("fast");
        props.setApiKey(apiKey.trim());
        props.setDomain(domain);
        props.setProtocol("https");
        props.setTemplate(template);
        props.setE2bVolumeName(volume);
        props.setE2bVolumeMountPath(mountPath);
        props.setTtlMinutes(10);
        props.setRequestTimeoutSeconds(60);

        AcsE2bSandboxClient client = new AcsE2bSandboxClient();
        inject(client, "properties", props);
        inject(client, "objectMapper", new ObjectMapper());
        client.init();

        String marker = "fast-live-" + UUID.randomUUID();
        String path = mountPath + "/" + marker + ".txt";
        String id = null;
        try {
            id = client.create(BigDecimal.valueOf(0.5), 1024, 10, Map.of("FAST_PROBE", "1"),
                    template, null);
            assertTrue(id != null && !id.isBlank(), "sandboxId");
            assertTrue(client.isAlive(id), "alive after create");

            client.renew(id, 20);

            client.writeTextFile(id, path, marker);
            AcsE2bSandboxClient.ExecResult cat = client.exec(id, "cat " + path);
            assertEquals(0, cat.exitCode(), "cat exit: " + cat.stderr());
            assertTrue(cat.stdout().contains(marker), "stdout=" + cat.stdout());

            AcsE2bSandboxClient.ExecResult deps = client.exec(id,
                    "python3 --version && command -v flock sha256sum opencode"
                            + " && opencode acp --help 2>&1 | grep -q 'Agent Client Protocol'");
            assertEquals(0, deps.exitCode(), deps.stderr());
            assertTrue(deps.stdout().contains("Python"), deps.stdout());
            assertTrue(deps.stdout().contains("/usr/bin/flock"), deps.stdout());

            AcsE2bSandboxClient.ExecResult volumeInfo = client.exec(id,
                    "df -h " + mountPath + " | tail -1");
            assertEquals(0, volumeInfo.exitCode(), volumeInfo.stderr());
            assertTrue(volumeInfo.stdout().contains(mountPath), volumeInfo.stdout());

            client.exec(id, "rm -f " + path);
        } finally {
            if (id != null) {
                client.kill(id);
            }
        }
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private static void inject(Object target, String field, Object value) throws Exception {
        var f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
