package ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link OpenSandboxExecBridge#writeBinaryFile} 默认实现：Base64 中间文件 + 容器内解码。
 */
class OpenSandboxExecBridgeTest {

    @Test
    void writeBinaryFile_uploadsBase64AndDecodesInContainer() throws Exception {
        List<String> writtenPaths = new ArrayList<>();
        List<String> writtenContents = new ArrayList<>();
        List<String> commands = new ArrayList<>();
        OpenSandboxExecBridge bridge = new OpenSandboxExecBridge() {
            @Override
            public OpenSandboxCommandResult exec(String instanceId, String sessionNum,
                                                 Map<String, String> env, long ttlMinutes,
                                                 String command) {
                commands.add(command);
                return new OpenSandboxCommandResult(0, "", "");
            }

            @Override
            public void writeTextFile(String instanceId, String sessionNum, Map<String, String> env,
                                      long ttlMinutes, String absolutePath, String utf8Content) {
                writtenPaths.add(absolutePath);
                writtenContents.add(utf8Content);
            }
        };

        byte[] content = new byte[] {0x00, 0x01, (byte) 0xFF};
        bridge.writeBinaryFile("ins", "ses", Map.of(), 30L, "/root/x y/logo.png", content);

        assertEquals(1, writtenPaths.size());
        assertTrue(writtenPaths.get(0).startsWith("/tmp/agentops_bin_"));
        assertEquals(Base64.getEncoder().encodeToString(content), writtenContents.get(0));
        String command = commands.get(0);
        assertTrue(command.contains("mkdir -p '/root/x y'"), command);
        assertTrue(command.contains("base64 -d"), command);
        assertTrue(command.contains("'/root/x y/logo.png'"), command);
    }

    @Test
    void writeBinaryFile_emptyContentWritesEmptyTextFile() throws Exception {
        List<String> writtenPaths = new ArrayList<>();
        OpenSandboxExecBridge bridge = new OpenSandboxExecBridge() {
            @Override
            public OpenSandboxCommandResult exec(String instanceId, String sessionNum,
                                                 Map<String, String> env, long ttlMinutes,
                                                 String command) {
                throw new AssertionError("empty content should not exec");
            }

            @Override
            public void writeTextFile(String instanceId, String sessionNum, Map<String, String> env,
                                      long ttlMinutes, String absolutePath, String utf8Content) {
                writtenPaths.add(absolutePath);
            }
        };

        bridge.writeBinaryFile("ins", "ses", Map.of(), 30L, "/root/empty.bin", new byte[0]);

        assertEquals(List.of("/root/empty.bin"), writtenPaths);
    }
}
