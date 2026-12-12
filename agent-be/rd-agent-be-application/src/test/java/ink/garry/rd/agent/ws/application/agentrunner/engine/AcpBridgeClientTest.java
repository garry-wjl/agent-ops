package ink.garry.rd.agent.ws.application.agentrunner.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class AcpBridgeClientTest {

    private OpenSandboxExecBridge execBridge;
    private SandboxProperties sandboxProperties;
    private AcpBridgeClient client;

    @BeforeEach
    void setUp() {
        execBridge = mock(OpenSandboxExecBridge.class);
        sandboxProperties = mock(SandboxProperties.class);
        when(sandboxProperties.getTtlMinutes()).thenReturn(60L);
        client = new AcpBridgeClient(execBridge, sandboxProperties, new AcpRunProperties());
    }

    @Test
    @DisplayName("拉起桥时校验脚本指纹，过期的运行进程被淘汰，热修对存量沙箱生效")
    void startBridge_evictsStaleProcess() throws Exception {
        when(execBridge.exec(anyString(), anyString(), anyMap(), anyLong(), anyString()))
                .thenReturn(new OpenSandboxCommandResult(0, "", ""));

        client.ensureBridge("inst-1", "SES1", Map.of(), "/workspace");

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(execBridge, atLeastOnce()).exec(eq("inst-1"), eq("SES1"), anyMap(), anyLong(),
                captor.capture());
        String command = captor.getAllValues().get(0);
        assertThat(command)
                .contains("flock -n .agentops-acp.lock")
                .contains("cat .agentops-acp.running.sha")
                .contains("sha256sum .agentops-acp-bridge.py")
                .contains("expected=${expected%% *}")
                .contains("grep -qaF .agentops-acp-bridge.py /proc/")
                .contains("kill $(cat .agentops-acp.pid)")
                .contains("rm -f .agentops-acp.port .agentops-acp.running.sha");
    }

    @Test
    @DisplayName("工作区写入：文本直写，二进制按前缀解码后走 writeBinaryFile")
    void pushWorkspace_writesTextAndDecodesBinary() throws Exception {
        OpenSandboxExecBridge bridge = mock(OpenSandboxExecBridge.class);
        SandboxProperties properties = mock(SandboxProperties.class);
        when(properties.getTtlMinutes()).thenReturn(30L);
        AcpBridgeClient client = new AcpBridgeClient(bridge, properties,
                mock(AcpRunProperties.class));

        Map<String, String> files = new LinkedHashMap<>();
        files.put("a.txt", "hello");
        files.put(".opencode/skill/SK1/assets/logo.png",
                AcpWorkspaceLayout.BINARY_CONTENT_PREFIX + "iVBORw0KGgo=");

        client.pushWorkspace("ins", "ses", Map.of(), "/root", files);

        verify(bridge).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/a.txt"), eq("hello"));
        verify(bridge, never()).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/.opencode/skill/SK1/assets/logo.png"), eq(""));

        ArgumentCaptor<byte[]> binary = ArgumentCaptor.forClass(byte[].class);
        verify(bridge).writeBinaryFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/.opencode/skill/SK1/assets/logo.png"), binary.capture());
        assertArrayEquals(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'},
                binary.getValue());
    }

    @Test
    @DisplayName("工作区写入：二进制前缀解码失败时回退为文本直写")
    void pushWorkspace_fallsBackToTextWhenBinaryInvalid() throws Exception {
        OpenSandboxExecBridge bridge = mock(OpenSandboxExecBridge.class);
        SandboxProperties properties = mock(SandboxProperties.class);
        when(properties.getTtlMinutes()).thenReturn(30L);
        AcpBridgeClient client = new AcpBridgeClient(bridge, properties,
                mock(AcpRunProperties.class));

        String invalid = AcpWorkspaceLayout.BINARY_CONTENT_PREFIX + "@@@";
        client.pushWorkspace("ins", "ses", Map.of(), "/root", Map.of("bad.bin", invalid));

        verify(bridge).writeTextFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/bad.bin"), eq(invalid));
        verify(bridge, never()).writeBinaryFile(eq("ins"), eq("ses"), anyMap(), eq(30L),
                eq("/root/bad.bin"), any(byte[].class));
    }

    @Test
    @DisplayName("runTurn 在启动轮次脚本前 chmod 600 turn JSON 与 turn.sh")
    void runTurn_chmodsTurnEnvFiles() throws Exception {
        org.mockito.Mockito.doAnswer(invocation -> {
            java.util.function.Consumer<String> onChunk = invocation.getArgument(5);
            onChunk.accept("END\t{}\n");
            return null;
        }).when(execBridge).execStreaming(anyString(), anyString(), anyMap(), anyLong(), anyString(), any());

        client.runTurn("inst-1", "SES1", Map.of(), "/workspace", line -> {
        });

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(execBridge).execStreaming(eq("inst-1"), eq("SES1"), anyMap(), anyLong(),
                captor.capture(), any());
        assertThat(captor.getValue())
                .contains("chmod 600 .agentops-env.turn .agentops-env.turn.sh")
                .contains("python3 -u .agentops-acp-turn.py");
    }

    @Test
    @DisplayName("附件落盘：按预签名链接在沙箱内下载，已存在则跳过")
    void materializeAttachments_downloadsMissingFiles() throws Exception {
        when(execBridge.exec(anyString(), anyString(), anyMap(), anyLong(), anyString()))
                .thenReturn(new OpenSandboxCommandResult(0, "", ""));

        Map<String, String> downloads = new LinkedHashMap<>();
        downloads.put("/tmp/agentops-attachments/a1.png", "https://oss.example/a1?Signature=x");
        downloads.put("/tmp/agentops-attachments/b2.jpg", "https://oss.example/b2?Signature=y");

        boolean ready = client.materializeAttachments("inst-1", "SES1", Map.of(), downloads,
                4 * 1024 * 1024);

        assertThat(ready).isTrue();
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(execBridge).exec(eq("inst-1"), eq("SES1"), anyMap(), anyLong(), captor.capture());
        assertThat(captor.getValue())
                .contains("mkdir -p '/tmp/agentops-attachments'")
                .contains("[ -s '/tmp/agentops-attachments/a1.png' ]")
                .contains("urllib.request.urlopen")
                .contains("mv '/tmp/agentops-attachments/a1.png.part' '/tmp/agentops-attachments/a1.png'")
                .contains("[ -s '/tmp/agentops-attachments/b2.jpg' ]");
    }

    @Test
    @DisplayName("附件落盘失败时返回 false，由引擎回退 Base64")
    void materializeAttachments_reportsFailure() throws Exception {
        when(execBridge.exec(anyString(), anyString(), anyMap(), anyLong(), anyString()))
                .thenReturn(new OpenSandboxCommandResult(1, "", ""));

        boolean ready = client.materializeAttachments("inst-1", "SES1", Map.of(),
                Map.of("/tmp/agentops-attachments/a1.png", "https://oss.example/a1"), 4 * 1024 * 1024);

        assertThat(ready).isFalse();
    }

    @Test
    @DisplayName("异常路径清理同时删除 turn JSON 与 turn.sh")
    void cleanupTurnEnvFiles_removesBothArtifacts() throws Exception {
        when(execBridge.exec(anyString(), anyString(), anyMap(), anyLong(), anyString()))
                .thenReturn(new OpenSandboxCommandResult(0, "", ""));

        client.cleanupTurnEnvFiles("inst-1", "SES1", Map.of(), "/workspace");

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(execBridge).exec(eq("inst-1"), eq("SES1"), anyMap(), anyLong(), captor.capture());
        assertThat(captor.getValue())
                .contains("rm -f .agentops-env.turn .agentops-env.turn.sh");
    }
}
