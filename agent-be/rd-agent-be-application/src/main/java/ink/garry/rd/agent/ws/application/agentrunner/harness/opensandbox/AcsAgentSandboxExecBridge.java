package ink.garry.rd.agent.ws.application.agentrunner.harness.opensandbox;

import ink.garry.rd.agent.ws.application.agentrunner.sandbox.HeaderEnvInjector;
import ink.garry.rd.agent.ws.application.sandbox.lifecycle.SessionSandboxLifecycleService;
import ink.garry.rd.agent.ws.application.sandbox.lifecycle.SessionSandboxSkillProjector;
import ink.garry.rd.agent.ws.application.sandbox.pool.SandboxPoolService;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.sandbox.acs.AcsE2bSandboxClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.function.Consumer;

/**
 * ACS Agent Sandbox 执行桥（{@code sandbox.provider=acs|fast}）：exec / 写文件走 E2B envd，
 * 会话复用走 {@link SandboxPoolService}。容器版与极速版共用同一套 E2B data plane。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "sandbox", name = "mock", havingValue = "false", matchIfMissing = true)
@ConditionalOnExpression("'${sandbox.provider:opensandbox}'.equalsIgnoreCase('acs')"
        + " or '${sandbox.provider:opensandbox}'.equalsIgnoreCase('fast')")
public class AcsAgentSandboxExecBridge implements OpenSandboxExecBridge {

    private final AcsE2bSandboxClient acsE2bSandboxClient;
    private final SandboxPoolService sandboxPoolService;
    private final SessionSandboxLifecycleService sessionSandboxLifecycleService;
    private final SessionSandboxSkillProjector sessionSandboxSkillProjector;

    @Override
    public String resolveInstanceId(
            String instanceId, String sessionNum, String sandboxNum, String agentNum) {
        try {
            String live = sessionSandboxLifecycleService.ensureAliveOrRebindForUse(
                    sessionNum, instanceId, sandboxNum, agentNum, "agent-exec");
            sessionSandboxSkillProjector.flush(sessionNum, live);
            return live;
        } catch (Exception e) {
            log.warn("[acs-exec] resolveInstanceId failed sessionNum={}: {}",
                    sessionNum, e.getMessage());
            throw new IllegalStateException(
                    "沙箱实例不可用或重建失败: " + e.getMessage(), e);
        }
    }

    @Override
    public OpenSandboxCommandResult exec(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String command)
            throws Exception {
        String target = instanceId;
        if (target == null || target.isBlank()) {
            target = resolveInstanceId(null, sessionNum, null, null);
        }
        if (target == null || target.isBlank()) {
            throw new IllegalStateException("沙箱实例不可用（instanceId 为空），请稍后重试");
        }
        String effective = HeaderEnvInjector.prefixExports(env, command);
        try {
            AcsE2bSandboxClient.ExecResult result = acsE2bSandboxClient.exec(target, effective);
            sandboxPoolService.markSessionActive(sessionNum);
            return new OpenSandboxCommandResult(result.exitCode(), result.stdout(), result.stderr());
        } catch (Exception e) {
            return retryOnceAfterRebind(target, sessionNum, env, effective, null, null, e, true);
        }
    }

    @Override
    public void execStreaming(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String command,
            Consumer<String> onStdout)
            throws Exception {
        String effective = HeaderEnvInjector.prefixExports(env, command);
        acsE2bSandboxClient.execStreaming(instanceId, effective, onStdout);
        sandboxPoolService.markSessionActive(sessionNum);
    }

    @Override
    public void writeTextFile(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String absolutePath,
            String utf8Content)
            throws Exception {
        try {
            acsE2bSandboxClient.writeTextFile(instanceId, absolutePath, utf8Content);
            sandboxPoolService.markSessionActive(sessionNum);
        } catch (Exception e) {
            retryOnceAfterRebind(
                    instanceId, sessionNum, env, null, absolutePath, utf8Content, e, false);
        }
    }

    private OpenSandboxCommandResult retryOnceAfterRebind(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            String command,
            String absolutePath,
            String utf8Content,
            Exception first,
            boolean isExec)
            throws Exception {
        if (!looksLikeDeadContainer(first)) {
            throw first;
        }
        log.warn("[acs-exec] container dead, rebind once sessionNum={} oldId={}: {}",
                sessionNum, instanceId, first.getMessage());
        String live = sessionSandboxLifecycleService.ensureAliveOrRebindForUse(
                sessionNum, instanceId, null, null, "agent-exec-rebind");
        if (live == null || live.equals(instanceId)) {
            throw new IllegalStateException(
                    "沙箱实例已到期且重建失败，请重试。原因: " + first.getMessage(), first);
        }
        if (isExec) {
            AcsE2bSandboxClient.ExecResult result = acsE2bSandboxClient.exec(live, command);
            sandboxPoolService.markSessionActive(sessionNum);
            return new OpenSandboxCommandResult(result.exitCode(), result.stdout(), result.stderr());
        }
        acsE2bSandboxClient.writeTextFile(live, absolutePath, utf8Content);
        sandboxPoolService.markSessionActive(sessionNum);
        return null;
    }

    private static boolean looksLikeDeadContainer(Exception e) {
        String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
        Throwable c = e.getCause();
        String cause = c != null && c.getMessage() != null ? c.getMessage().toLowerCase() : "";
        String all = msg + " " + cause;
        return all.contains("not found")
                || all.contains("no such")
                || all.contains("404")
                || all.contains("410")
                || all.contains("502")
                || all.contains("connection refused")
                || all.contains("connection reset")
                || all.contains("unavailable")
                || all.contains("dead")
                || all.contains("gone");
    }
}
