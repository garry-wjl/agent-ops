package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.function.Consumer;

/**
 * ACP 桥的容器内驱动：只做 exec 与行切分，不解析业务语义。
 * <p>
 * 平台与沙箱之间没有入站通道，因此桥只能被 exec 驱动；
 * 每轮通过一次 exec 启动瘦客户端，由它把帧写到标准输出。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AcpBridgeClient {

    /** 桥启动等待上限：100 次 × 200ms */
    private static final int BRIDGE_WAIT_ROUNDS = 100;
    private static final long BRIDGE_WAIT_MILLIS = 200L;

    private final OpenSandboxExecBridge execBridge;
    private final SandboxProperties sandboxProperties;

    /**
     * 写入配置面与运行面文件。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     * @param files      相对路径 → 内容
     */
    public void pushWorkspace(String instanceId, String sessionNum, Map<String, String> env,
                              String root, Map<String, String> files) {
        files.forEach((path, content) -> {
            try {
                execBridge.writeTextFile(instanceId, sessionNum, env,
                        sandboxProperties.getTtlMinutes(), root + "/" + path, content == null ? "" : content);
            } catch (Exception ex) {
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "工作区文件写入失败 " + path + ": " + ex.getMessage());
            }
        });
    }

    /**
     * 幂等启动桥：已在运行则直接复用。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     */
    public void ensureBridge(String instanceId, String sessionNum, Map<String, String> env, String root) {
        String command = "cd " + quote(root)
                + " && (pgrep -f agentops-acp-bridge.py >/dev/null 2>&1"
                + " || nohup python3 -u .agentops-acp-bridge.py >/dev/null 2>&1 &)"
                + " ; for i in $(seq 1 " + BRIDGE_WAIT_ROUNDS + "); do"
                + " [ -s .agentops-acp.port ] && exit 0; sleep " + (BRIDGE_WAIT_MILLIS / 1000.0) + "; done; exit 1";
        try {
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), command);
            if (result.exitCode() == null || result.exitCode() != 0) {
                String stderr = result.stderr() == null ? "" : result.stderr();
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "ACP 桥启动失败: " + tail(stderr));
            }
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "ACP 桥启动失败: " + ex.getMessage());
        }
    }

    /**
     * 跑一轮：逐行回调桥输出的帧。
     *
     * @param instanceId     沙箱实例
     * @param sessionNum     会话编号
     * @param env            执行环境
     * @param root           工作区根目录
     * @param timeoutSeconds 本轮超时（秒）
     * @param onLine         行回调
     */
    public void runTurn(String instanceId, String sessionNum, Map<String, String> env, String root,
                        long timeoutSeconds, Consumer<String> onLine) {
        String command = "cd " + quote(root)
                + " && ACP_TURN_TIMEOUT_SECONDS=" + timeoutSeconds
                + " python3 -u .agentops-acp-turn.py";
        StringBuilder buffer = new StringBuilder();
        try {
            execBridge.execStreaming(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(), command,
                    chunk -> {
                        synchronized (buffer) {
                            buffer.append(chunk);
                            int index;
                            while ((index = buffer.indexOf("\n")) >= 0) {
                                String line = buffer.substring(0, index);
                                buffer.delete(0, index + 1);
                                if (!line.isBlank()) {
                                    onLine.accept(line);
                                }
                            }
                        }
                    });
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "ACP 执行失败: " + ex.getMessage());
        }
        synchronized (buffer) {
            if (!buffer.isEmpty()) {
                onLine.accept(buffer.toString());
            }
        }
    }

    private static String tail(String stderr) {
        String value = stderr == null ? "" : stderr.trim();
        return value.length() <= 300 ? value : value.substring(value.length() - 300);
    }

    /** 单引号包裹，避免路径中的特殊字符被 shell 解释。 */
    static String quote(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
