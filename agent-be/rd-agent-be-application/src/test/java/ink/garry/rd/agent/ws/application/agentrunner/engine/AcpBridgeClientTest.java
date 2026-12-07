package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ACP 工作区写入：文本直写，二进制按前缀解码后走 writeBinaryFile。
 */
class AcpBridgeClientTest {

    @Test
    void pushWorkspace_writesTextAndDecodesBinary() throws Exception {
        OpenSandboxExecBridge execBridge = mock(OpenSandboxExecBridge.class);
        SandboxProperties sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.getTtlMinutes()).thenReturn(30L);
        AcpBridgeClient client = new AcpBridgeClient(execBridge, sandboxProperties,
                mock(AcpRunProperties.class));

        Map<String, String> files = new LinkedHashMap<>();
        files.put("a.txt", "hello");
        files.put(".opencode/skill/SK1/assets/logo.png",
                AcpWorkspaceLayout.BINARY_CONTENT_PREFIX + "iVBORw0KGgo=");

        client.pushWorkspace("ins", "ses", Map.of(), "/root", files);

        verify(execBridge).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/a.txt"), eq("hello"));
        verify(execBridge, never()).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/.opencode/skill/SK1/assets/logo.png"), eq(""));

        ArgumentCaptor<byte[]> binary = ArgumentCaptor.forClass(byte[].class);
        verify(execBridge).writeBinaryFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/.opencode/skill/SK1/assets/logo.png"), binary.capture());
        assertArrayEquals(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'},
                binary.getValue());
    }

    @Test
    void pushWorkspace_fallsBackToTextWhenBinaryInvalid() throws Exception {
        OpenSandboxExecBridge execBridge = mock(OpenSandboxExecBridge.class);
        SandboxProperties sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.getTtlMinutes()).thenReturn(30L);
        AcpBridgeClient client = new AcpBridgeClient(execBridge, sandboxProperties,
                mock(AcpRunProperties.class));

        String invalid = AcpWorkspaceLayout.BINARY_CONTENT_PREFIX + "@@@";
        client.pushWorkspace("ins", "ses", Map.of(), "/root", Map.of("bad.bin", invalid));

        verify(execBridge).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/bad.bin"), eq(invalid));
        verify(execBridge, never()).writeBinaryFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/bad.bin"), org.mockito.ArgumentMatchers.any(byte[].class));
    }
}
