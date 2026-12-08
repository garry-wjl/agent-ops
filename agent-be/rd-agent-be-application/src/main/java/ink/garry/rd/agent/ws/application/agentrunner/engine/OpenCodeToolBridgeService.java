package ink.garry.rd.agent.ws.application.agentrunner.engine;

import cn.hutool.core.collection.CollUtil;
import cn.hutool.core.util.StrUtil;
import com.alibaba.fastjson2.JSON;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.application.tool.ToolQueryService;
import ink.garry.rd.agent.ws.application.tool.factory.ToolRunnerFactory;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.client.tool.dto.ToolDTO;
import ink.garry.rd.agent.ws.domain.session.Session;
import ink.garry.rd.agent.ws.domain.session.repository.SessionRepository;
import ink.garry.rd.agent.ws.domain.tool.valueobject.CreationMode;
import ink.garry.rd.agent.ws.domain.tool.valueobject.PackageMode;
import ink.garry.rd.agent.ws.domain.tool.valueobject.ToolType;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import jakarta.annotation.Resource;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RBucket;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * OpenCode 沙箱工具桥：校验会话绑定后，用现有 {@link ToolRunnerFactory} 执行 FunctionCall。
 */
@Slf4j
@Service
public class OpenCodeToolBridgeService {

    static final String INBOUND_HEADERS_KEY = "opencode:inbound-headers:";

    @Resource
    private AgentQueryService agentQueryService;
    @Resource
    private SessionRepository sessionRepository;
    @Resource
    private ToolQueryService toolQueryService;
    @Resource
    private ToolRunnerFactory toolRunnerFactory;
    @Resource
    private RedissonClient redissonClient;
    @Resource
    private SandboxProperties sandboxProperties;

    /** 单次 FunctionCall 工具最长等待；与沙箱内 MCP 脚本的 AGENTOPS_TOOL_TIMEOUT_SECONDS 对齐 */
    @Value("${app.agent-engine.tool-timeout:4h}")
    private Duration toolTimeout = Duration.ofHours(4);

    /**
     * 执行已绑定的 FunctionCall（按 LLM 函数名）。
     *
     * @param sessionNum 会话编号
     * @param runId      运行编号（可空）
     * @param toolName   函数名
     * @param arguments  实参
     * @return 文本结果
     */
    public String execute(String sessionNum, String runId, String toolName, Map<String, Object> arguments) {
        if (StrUtil.isBlank(sessionNum) || StrUtil.isBlank(toolName)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "缺少 sessionNum 或 toolName");
        }
        if ("request_user_input".equals(toolName)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "表单请走 OpenCode 原生 form 事件，不经工具桥调用 request_user_input");
        }
        Session session = sessionRepository.findByNum(sessionNum);
        if (session == null || StrUtil.isBlank(session.getAgentNum())) {
            throw new BusinessException(BizCode.NOT_FOUND.getCode(), "会话不存在");
        }
        AgentDTO agent = agentQueryService.loadAgentForDebug(
                session.getAgentNum(), session.getAgentVersionNum());
        if (agent == null || agent.getConfigSnapshot() == null
                || ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.fromLegacy(
                        agent.getConfigSnapshot().getEngine())
                        != ink.garry.rd.agent.ws.domain.agent.valueobject.AgentEngine.ACP) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "非 ACP 会话");
        }
        Map<String, String> inbound = loadInboundHeaders(sessionNum);
        // 与沙箱进程使用同一份 header→env 映射，供端点 header / body 中的 {env:NAME} 占位解析
        Map<String, String> env = HeaderEnvInjector.resolve(agent.getConfigSnapshot(), inbound);
        List<AgentTool> tools = buildBoundFunctionTools(agent.getConfigSnapshot(), inbound, env);
        AgentTool matched = tools.stream()
                .filter(t -> toolName.equals(t.getName()))
                .findFirst()
                .orElse(null);
        if (matched == null) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                    "工具未绑定或不存在: " + toolName);
        }
        ToolCallParam param = ToolCallParam.builder()
                .input(arguments == null ? Map.of() : arguments)
                .build();
        ToolResultBlock result = matched.callAsync(param).block(toolTimeout);
        String text = extractText(result);
        log.info("[opencode][tool-bridge] sessionNum={} runId={} toolName={} chars={}",
                sessionNum, runId, toolName, text == null ? 0 : text.length());
        return text == null ? "" : text;
    }

    /**
     * 生成沙箱内本地 MCP 脚本读取的工具清单（name/description/parameters）。
     * <p>
     * ACP 通道与 OpenCode 原生通道共用同一份 stdio MCP 脚本，清单缺失时工具不可用。
     *
     * @param snapshot       配置快照
     * @param inboundHeaders 入站头
     * @return JSON 数组文本；无可用 FunctionCall 工具时返回空串
     */
    public String fcToolsJson(AgentDTO.ConfigSnapshot snapshot, Map<String, String> inboundHeaders) {
        List<AgentTool> tools = buildBoundFunctionTools(snapshot, inboundHeaders);
        if (CollUtil.isEmpty(tools)) {
            return "";
        }
        List<Map<String, Object>> schemas = new ArrayList<>();
        for (AgentTool tool : tools) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("name", tool.getName());
            one.put("description", tool.getDescription() == null ? "" : tool.getDescription());
            one.put("parameters", tool.getParameters() == null ? Map.of() : tool.getParameters());
            schemas.add(one);
        }
        return JSON.toJSONString(schemas);
    }

    /**
     * 解析快照上可暴露给 OpenCode 的 FC 工具列表（含 EXISTING_API）。
     */
    public List<AgentTool> buildBoundFunctionTools(AgentDTO.ConfigSnapshot snapshot,
                                                   Map<String, String> inboundHeaders) {
        return buildBoundFunctionTools(snapshot, inboundHeaders, Map.of());
    }

    /**
     * 解析快照上可暴露给 OpenCode 的 FC 工具列表（含 EXISTING_API），并把当轮 env 绑定到工具实例。
     *
     * @param snapshot       配置快照
     * @param inboundHeaders 入站头
     * @param env            当轮 header→env（供 {@code {env:NAME}} 占位解析；可空）
     * @return FC 工具列表
     */
    public List<AgentTool> buildBoundFunctionTools(AgentDTO.ConfigSnapshot snapshot,
                                                   Map<String, String> inboundHeaders,
                                                   Map<String, String> env) {
        List<AgentTool> out = new ArrayList<>();
        for (AgentDTO.ConfigSnapshot.ToolRef ref : resolveToolRefs(snapshot)) {
            ToolDTO tool = toolQueryService.findByNum(ref.getToolNum());
            if (tool == null) {
                throw new BusinessException(BizCode.INVALID_PARAM.getCode(),
                        "工具 " + ref.getToolNum() + " 加载失败");
            }
            if (isRemoteMcp(tool)) {
                continue;
            }
            List<AgentTool> built = toolRunnerFactory.buildTools(tool, inboundHeaders, env);
            if (CollUtil.isEmpty(built)) {
                continue;
            }
            boolean concrete = ref.getItemKind() != null && !ref.getItemKind().isBlank();
            if (!concrete) {
                out.addAll(built);
                continue;
            }
            for (AgentTool agentTool : built) {
                if (matchesFcBinding(agentTool, ref)) {
                    out.add(agentTool);
                }
            }
        }
        return out;
    }

    /** 优先 toolRefs，否则 toolNums 整组。 */
    public static List<AgentDTO.ConfigSnapshot.ToolRef> resolveToolRefs(AgentDTO.ConfigSnapshot snapshot) {
        if (snapshot == null) {
            return List.of();
        }
        if (snapshot.getToolRefs() != null && !snapshot.getToolRefs().isEmpty()) {
            return snapshot.getToolRefs().stream()
                    .filter(ref -> ref != null && StrUtil.isNotBlank(ref.getToolNum()))
                    .toList();
        }
        if (snapshot.getToolNums() == null || snapshot.getToolNums().isEmpty()) {
            return List.of();
        }
        return snapshot.getToolNums().stream()
                .filter(StrUtil::isNotBlank)
                .map(num -> AgentDTO.ConfigSnapshot.ToolRef.builder().toolNum(num).build())
                .toList();
    }

    public static boolean isRemoteMcp(ToolDTO tool) {
        return tool != null
                && ToolType.MCP.name().equals(tool.getType())
                && CreationMode.REMOTE.name().equals(tool.getCreationMode());
    }

    public static boolean isFunctionCallLike(ToolDTO tool) {
        if (tool == null) {
            return false;
        }
        if (ToolType.FUNCTION_CALL.name().equals(tool.getType())) {
            return true;
        }
        return ToolType.MCP.name().equals(tool.getType())
                && PackageMode.EXISTING_API.name().equals(tool.getPackageMode());
    }

    /**
     * 请求线程抓取的入站头写入 Redis，供异步 prefetch / 工具桥复用。
     */
    public void storeInboundHeaders(String sessionNum, Map<String, String> headers) {
        if (StrUtil.isBlank(sessionNum)) {
            return;
        }
        Map<String, String> safe = headers == null ? Map.of() : new LinkedHashMap<>(headers);
        RBucket<String> bucket = redissonClient.getBucket(INBOUND_HEADERS_KEY + sessionNum);
        bucket.set(JSON.toJSONString(safe), Duration.ofMinutes(Math.max(1L, sandboxProperties.getTtlMinutes())));
    }

    public Map<String, String> loadInboundHeaders(String sessionNum) {
        if (StrUtil.isBlank(sessionNum)) {
            return Map.of();
        }
        RBucket<String> bucket = redissonClient.getBucket(INBOUND_HEADERS_KEY + sessionNum);
        String raw = bucket.get();
        if (StrUtil.isBlank(raw)) {
            return Map.of();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, String> map = JSON.parseObject(raw, Map.class);
            return map == null ? Map.of() : map;
        } catch (Exception ex) {
            log.warn("[opencode][tool-bridge] parse inbound headers failed sessionNum={}: {}",
                    sessionNum, ex.getMessage());
            return Map.of();
        }
    }

    private static boolean matchesFcBinding(AgentTool tool, AgentDTO.ConfigSnapshot.ToolRef ref) {
        if (!(tool instanceof ink.garry.rd.agent.ws.application.agentrunner.tool.FunctionCallTool fct)
                || fct.getEndpoint() == null) {
            return false;
        }
        if (!"FC_ENDPOINT".equalsIgnoreCase(StrUtil.nullToEmpty(ref.getItemKind()))) {
            return false;
        }
        String method = StrUtil.blankToDefault(fct.getEndpoint().getMethod(), "GET").toUpperCase();
        String path = StrUtil.nullToEmpty(fct.getEndpoint().getPath());
        return method.equalsIgnoreCase(StrUtil.blankToDefault(ref.getMethod(), "GET"))
                && path.equals(StrUtil.nullToEmpty(ref.getPath()));
    }

    private static String extractText(ToolResultBlock block) {
        if (block == null || block.getOutput() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (ContentBlock part : block.getOutput()) {
            if (part instanceof TextBlock text && text.getText() != null) {
                sb.append(text.getText());
            }
        }
        return sb.toString();
    }
}
