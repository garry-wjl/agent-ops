package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.application.agentrunner.engine.OpenCodeAgentEngine;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OpenCode 的配置面渲染器。
 * <p>
 * 复用现有 {@link OpenCodeAgentEngine#buildStaticWorkspaceFiles} 的组装逻辑，保证
 * 迁移后写出的 opencode.json / Skill / 密钥与现网完全一致；
 * 仅剔除只服务于 HTTP 通道的脚本，避免 ACP 通道里出现两套运行方式。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OpenCodeProfileRenderer implements EngineConfigRenderer {

    /** 仅 HTTP 通道使用的运行脚本，ACP 通道不写 */
    private static final List<String> HTTP_ONLY_FILES = List.of(
            ".agentops-turn.py", ".agentops-serve.sh", ".agentops-warmup.py", ".agentops-server-password");

    private final OpenCodeAgentEngine openCodeAgentEngine;

    @Override
    public AcpEngineProfile profile() {
        return AcpEngineProfile.OPENCODE;
    }

    @Override
    public List<String> skillPrefixes() {
        return List.of(OpenCodeAgentEngine.SKILL_DIR);
    }

    @Override
    public Map<String, String> render(EngineConfigContext context) {
        Map<String, String> files = new LinkedHashMap<>();
        try {
            files.putAll(openCodeAgentEngine.buildStaticWorkspaceFiles(
                    context.workspaceNum(), context.snapshot(), context.credential(), context.sessionNum()));
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "工作区配置渲染失败: " + ex.getMessage());
        }
        HTTP_ONLY_FILES.forEach(files::remove);
        files.put(AcpWorkspaceLayout.PROMPT_FILE, context.prompt() == null ? "" : context.prompt());
        files.put(AcpWorkspaceLayout.SCHEMA_FILE,
                context.schema() == null ? "" : context.schema().toString());
        log.debug("[acp] 配置面渲染完成 profile={} files={}", profile(), files.size());
        return files;
    }
}
