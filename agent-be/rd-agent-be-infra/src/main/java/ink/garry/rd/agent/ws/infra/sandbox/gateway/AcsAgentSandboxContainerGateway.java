package ink.garry.rd.agent.ws.infra.sandbox.gateway;

import ink.garry.rd.agent.ws.domain.sandbox.gateway.SandboxContainerGateway;
import ink.garry.rd.agent.ws.infra.sandbox.acs.AcsE2bSandboxClient;
import jakarta.annotation.Resource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;

/**
 * ACS Agent Sandbox 容器网关（{@code sandbox.provider=acs|fast}）。
 * <p>
 * 容器版与极速版共用 E2B 协议，仅创建参数（模板、OSS 卷）不同；
 * 会话级 OSS subPath 永久关闭：{@link #isolatesWorkspaceBySession()} 恒为 false。
 */
@Component
@ConditionalOnProperty(prefix = "sandbox", name = "mock", havingValue = "false", matchIfMissing = true)
@ConditionalOnExpression("'${sandbox.provider:opensandbox}'.equalsIgnoreCase('acs')"
        + " or '${sandbox.provider:opensandbox}'.equalsIgnoreCase('fast')")
public class AcsAgentSandboxContainerGateway implements SandboxContainerGateway {

    @Resource
    private AcsE2bSandboxClient acsE2bSandboxClient;

    @Override
    public String create(BigDecimal cpu, int memoryMb, int aliveMinutes,
                         String workspaceSubPath, Map<String, String> env) {
        // 默认引擎不挂会话目录。OpenCode 走 createWithTemplate。
        return acsE2bSandboxClient.create(cpu, memoryMb, aliveMinutes, env);
    }

    @Override
    public String createWithTemplate(BigDecimal cpu, int memoryMb, int aliveMinutes,
                                     String workspaceSubPath, Map<String, String> env, String template) {
        return acsE2bSandboxClient.create(cpu, memoryMb, aliveMinutes, env, template, workspaceSubPath);
    }

    @Override
    public boolean isolatesWorkspaceBySession() {
        return false;
    }

    @Override
    public void kill(String instanceId) {
        acsE2bSandboxClient.kill(instanceId);
    }

    @Override
    public boolean isAlive(String instanceId) {
        return acsE2bSandboxClient.isAlive(instanceId);
    }

    @Override
    public void renew(String instanceId, int aliveMinutes) {
        acsE2bSandboxClient.renew(instanceId, aliveMinutes);
    }
}
