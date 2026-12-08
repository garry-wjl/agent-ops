package ink.garry.rd.agent.ws.application.agentrunner.engine;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实执行沙箱内本地 FC MCP 脚本：验证协议应答与「每轮 env 文件覆盖进程环境」。
 * <p>
 * 用 JDK 内置 HttpServer 模拟 agent-be 工具桥；无 python3 的环境自动跳过。
 */
class OpenCodeFcMcpScriptTest {

    @TempDir
    Path workspace;

    @Test
    void script_servesToolsAndReadsTurnEnvOverProcessEnv() throws Exception {
        Assumptions.assumeTrue(pythonAvailable(), "python3 不可用，跳过");

        AtomicReference<String> receivedBody = new AtomicReference<>();
        AtomicReference<String> receivedToken = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/internal/agent-engine/tool", exchange -> {
            receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            receivedToken.set(exchange.getRequestHeaders().getFirst("X-Agent-Engine-Token"));
            byte[] resp = "{\"data\":{\"content\":\"pong\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(resp);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            Files.writeString(workspace.resolve(OpenCodeAgentEngine.FC_TOOLS_FILE),
                    "[{\"name\":\"ping_api\",\"description\":\"ping\",\"parameters\":{\"type\":\"object\"}}]",
                    StandardCharsets.UTF_8);
            Files.writeString(workspace.resolve(OpenCodeAgentEngine.FC_MCP_SCRIPT),
                    OpenCodeAgentEngine.fcMcpScript(), StandardCharsets.UTF_8);
            // 每轮 env 文件带有本轮会话号与桥参数；进程环境故意给不同的值，验证文件优先
            Files.writeString(workspace.resolve(OpenCodeAgentEngine.ENV_TURN_FILE),
                    "{\"AGENTOPS_BRIDGE_BASE_URL\":\"" + baseUrl + "\","
                            + "\"AGENTOPS_BRIDGE_TOKEN\":\"tk-from-file\","
                            + "\"AGENTOPS_SESSION_NUM\":\"SES-FILE\"}",
                    StandardCharsets.UTF_8);

            ProcessBuilder builder = new ProcessBuilder("python3", "-u", OpenCodeAgentEngine.FC_MCP_SCRIPT);
            builder.directory(workspace.toFile());
            builder.redirectErrorStream(true);
            builder.environment().put("AGENTOPS_SESSION_NUM", "SES-PROCESS");
            Process process = builder.start();
            String input = ""
                    + "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n"
                    + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"ping_api\",\"arguments\":{\"q\":\"1\"}}}\n";
            process.getOutputStream().write(input.getBytes(StandardCharsets.UTF_8));
            process.getOutputStream().close();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "脚本未退出: " + output);

            assertTrue(output.contains("\"serverInfo\""), output);
            assertTrue(output.contains("ping_api"), output);
            assertTrue(output.contains("pong"), output);

            assertEquals("tk-from-file", receivedToken.get());
            String body = receivedBody.get();
            assertTrue(body != null && body.contains("\"sessionNum\": \"SES-FILE\""), body);
        } finally {
            server.stop(0);
        }
    }

    private static boolean pythonAvailable() {
        try {
            Process p = new ProcessBuilder(List.of("python3", "--version")).start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException ex) {
            return false;
        }
    }
}
