package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import ink.garry.rd.agent.ws.infra.model.gateway.ModelCredential;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** CodeBuddy：凭证走环境变量，指令文件 CODEBUDDY.md。 */
@Component
public class CodeBuddyProfileRenderer extends AbstractInstructionProfileRenderer {

    @Override
    public AcpEngineProfile profile() {
        return AcpEngineProfile.CODEBUDDY;
    }

    @Override
    protected String instructionFile() {
        return "CODEBUDDY.md";
    }

    @Override
    protected Map<String, String> credentialEnv(ModelCredential credential) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("CODEBUDDY_API_KEY", credential.apiKey());
        env.put("CODEBUDDY_BASE_URL", credential.baseUrl());
        env.put("CODEBUDDY_MODEL", credential.modelId());
        return env;
    }
}
