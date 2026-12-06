package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Claude Code：Anthropic 环境变量，指令文件 CLAUDE.md。 */
@Component
public class ClaudeCodeProfileRenderer extends AbstractInstructionProfileRenderer {

    @Override
    public AcpEngineProfile profile() {
        return AcpEngineProfile.CLAUDE_CODE;
    }

    @Override
    protected String instructionFile() {
        return "CLAUDE.md";
    }

    @Override
    protected Map<String, String> credentialEnv(ModelCredential credential) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ANTHROPIC_API_KEY", credential.apiKey());
        env.put("ANTHROPIC_BASE_URL", credential.baseUrl());
        env.put("ANTHROPIC_MODEL", credential.modelId());
        return env;
    }
}
