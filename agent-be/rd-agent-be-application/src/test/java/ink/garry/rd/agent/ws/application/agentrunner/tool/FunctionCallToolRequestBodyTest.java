package ink.garry.rd.agent.ws.application.agentrunner.tool;

import ink.garry.rd.agent.ws.client.tool.dto.ApiEndpointDTO;
import ink.garry.rd.agent.ws.client.tool.dto.ApiHeaderDTO;
import ink.garry.rd.agent.ws.infra.common.client.functioncall.FunctionCallHttpRequest;
import ink.garry.rd.agent.ws.infra.common.client.functioncall.FunctionCallHttpResponse;
import ink.garry.rd.agent.ws.infra.common.client.functioncall.FunctionCallInvoker;
import io.agentscope.core.tool.ToolCallParam;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FunctionCallToolRequestBodyTest {

    @Test
    void callAsync_shouldSerializeBodyAndPassToInvoker() {
        AtomicReference<FunctionCallHttpRequest> captured = new AtomicReference<>();
        FunctionCallInvoker invoker = new FunctionCallInvoker() {
            @Override
            public FunctionCallHttpResponse invoke(FunctionCallHttpRequest request) {
                captured.set(request);
                return new FunctionCallHttpResponse(200, "{\"ok\":true}");
            }
        };

        ApiEndpointDTO endpoint = ApiEndpointDTO.builder()
                .method("POST")
                .path("/users")
                .requestBodyRequired(true)
                .requestBodySchema(Map.of("type", "object"))
                .build();

        FunctionCallTool tool = new FunctionCallTool(
                "create_user",
                "create",
                Map.of(),
                "https://api.example.com",
                endpoint,
                invoker,
                null,
                null);

        ToolCallParam param = ToolCallParam.builder()
                .input(Map.of("body", Map.of("name", "alice")))
                .build();

        tool.callAsync(param).block();

        FunctionCallHttpRequest req = captured.get();
        assertNotNull(req);
        assertEquals("POST", req.method());
        assertEquals("https://api.example.com/users", req.url());
        assertNotNull(req.body());
        assertTrue(req.body().contains("alice"));
        assertTrue(req.body().contains("name"));
    }

    @Test
    void callAsync_shouldResolveEnvPlaceholdersInHeadersAndBody() {
        AtomicReference<FunctionCallHttpRequest> captured = new AtomicReference<>();
        FunctionCallInvoker invoker = new FunctionCallInvoker() {
            @Override
            public FunctionCallHttpResponse invoke(FunctionCallHttpRequest request) {
                captured.set(request);
                return new FunctionCallHttpResponse(200, "{\"ok\":true}");
            }
        };

        ApiEndpointDTO endpoint = ApiEndpointDTO.builder()
                .method("POST")
                .path("/users")
                .headers(java.util.List.of(
                        ApiHeaderDTO.builder()
                                .name("Authorization")
                                .defaultValue("Bearer {env:API_TOKEN}")
                                .build(),
                        ApiHeaderDTO.builder()
                                .name("X-Missing")
                                .defaultValue("{env:NOT_SET}")
                                .build()))
                .requestBodyRequired(true)
                .requestBodySchema(Map.of("type", "object"))
                .build();

        FunctionCallTool tool = new FunctionCallTool(
                "create_user",
                "create",
                Map.of(),
                "https://api.example.com",
                endpoint,
                invoker,
                null,
                Map.of("API_TOKEN", "tkn-123", "USER", "bob"));

        ToolCallParam param = ToolCallParam.builder()
                .input(Map.of("body", Map.of("name", "{env:USER}", "token", "{env:API_TOKEN}")))
                .build();

        tool.callAsync(param).block();

        FunctionCallHttpRequest req = captured.get();
        assertNotNull(req);
        assertEquals("Bearer tkn-123", req.headers().get("Authorization"));
        // 未命中占位解析为空串，按既有「空值省略」规则不注入该头
        assertTrue(!req.headers().containsKey("X-Missing"));
        assertNotNull(req.body());
        assertTrue(req.body().contains("bob"), req.body());
        assertTrue(req.body().contains("tkn-123"), req.body());
        assertTrue(!req.body().contains("{env:"), req.body());
    }
}
