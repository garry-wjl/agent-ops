package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Qwen Code：OpenAI 兼容环境变量，指令文件 QWEN.md。 */
@Component
public class QwenCodeProfileRenderer extends AbstractInstructionProfileRenderer {

    @Override
    public AcpEngineProfile profile() {
        return AcpEngineProfile.QWEN_CODE;
    }

    @Override
    protected String instructionFile() {
        return "QWEN.md";
    }

    @Override
    protected Map<String, String> credentialEnv(ModelCredential credential) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("OPENAI_API_KEY", credential.apiKey());
        env.put("OPENAI_BASE_URL", credential.baseUrl());
        env.put("OPENAI_MODEL", credential.modelId());
        return env;
    }
}
