package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 以「指令文件 + 环境变量」接入的 ACP 引擎基类。
 * <p>
 * 适用于通过环境变量注入凭证、通过项目级指令文件注入系统提示词的引擎
 * （CodeBuddy / Qwen Code / Claude Code）。凭证只写环境变量，不落文件。
 */
public abstract class AbstractInstructionProfileRenderer implements EngineConfigRenderer {

    /**
     * @return 该引擎读取的指令文件名
     */
    protected abstract String instructionFile();

    /**
     * 凭证环境变量。
     *
     * @param credential 模型凭证
     * @return 环境变量表
     */
    protected abstract Map<String, String> credentialEnv(ModelCredential credential);

    @Override
    public Map<String, String> render(EngineConfigContext context) {
        Map<String, String> files = new LinkedHashMap<>();
        String system = context.snapshot() == null || context.snapshot().getSystemPrompt() == null
                ? "" : context.snapshot().getSystemPrompt();
        files.put(instructionFile(), system);
        files.put(AcpWorkspaceLayout.PROMPT_FILE, context.prompt() == null ? "" : context.prompt());
        files.put(AcpWorkspaceLayout.SCHEMA_FILE,
                context.schema() == null ? "" : context.schema().toString());
        return files;
    }

    @Override
    public Map<String, String> env(EngineConfigContext context) {
        ModelCredential credential = context.credential();
        return credential == null ? Map.of() : new LinkedHashMap<>(credentialEnv(credential));
    }
}
