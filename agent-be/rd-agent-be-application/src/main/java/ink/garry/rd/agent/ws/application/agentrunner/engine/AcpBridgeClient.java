package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.domain.sandbox.valueobject.AcpWorkspaceLayout;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxCommandResult;
import ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox.OpenSandboxExecBridge;
import ink.garry.rd.agent.ws.infra.common.client.sandbox.SandboxProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Base64;
import java.util.LinkedHashMap;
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

    /** 桥就绪轮询间隔 */
    private static final long BRIDGE_POLL_MILLIS = 500L;
    /** 桥启动互斥锁文件（沙箱内） */
    private static final String LOCK_FILE = ".agentops-acp.lock";
    /** 沙箱内下载片段：python3 为运行时必装，避免依赖 curl；超时防止网络黑洞挂死 */
    private static final String DOWNLOAD_SNIPPET =
            "import sys,urllib.request;d=urllib.request.urlopen(sys.argv[1],timeout=20).read();"
                    + "open(sys.argv[2],\"wb\").write(d)";

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final OpenSandboxExecBridge execBridge;
    private final SandboxProperties sandboxProperties;
    private final AcpRunProperties acpRunProperties;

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
            String target = root + "/" + path;
            try {
                byte[] binary = decodeBinary(content);
                if (binary != null) {
                    execBridge.writeBinaryFile(instanceId, sessionNum, env,
                            sandboxProperties.getTtlMinutes(), target, binary);
                } else {
                    execBridge.writeTextFile(instanceId, sessionNum, env,
                            sandboxProperties.getTtlMinutes(), target, content == null ? "" : content);
                }
            } catch (Exception ex) {
                throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                        "工作区文件写入失败 " + path + ": " + ex.getMessage());
            }
        });
    }

    /**
     * 解析二进制传输值（{@link AcpWorkspaceLayout#BINARY_CONTENT_PREFIX} + Base64）。
     *
     * @param content 传输值
     * @return 原始字节；非二进制或 Base64 非法时返回 {@code null}（按文本落盘）
     */
    private static byte[] decodeBinary(String content) {
        if (content == null || !content.startsWith(AcpWorkspaceLayout.BINARY_CONTENT_PREFIX)) {
            return null;
        }
        String base64 = content.substring(AcpWorkspaceLayout.BINARY_CONTENT_PREFIX.length());
        try {
            return Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException ex) {
            log.warn("[acp] 工作区二进制内容 Base64 非法，按文本落盘: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * 在沙箱内按预签名链接落盘附件（存在即复用，跨轮缓存）。
     * <p>
     * 任一下载失败或超过大小上限即整体返回 {@code false}，由调用方回退 Base64；日志不回显签名 URL。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param pathToUrl  沙箱绝对路径 → 预签名 URL
     * @param maxBytes   单文件字节上限
     * @return 全部文件是否就绪
     */
    public boolean materializeAttachments(String instanceId, String sessionNum, Map<String, String> env,
                                          Map<String, String> pathToUrl, long maxBytes) {
        if (pathToUrl == null || pathToUrl.isEmpty()) {
            return true;
        }
        String dir = acpRunProperties.getAttachmentDir();
        if (dir == null || dir.isBlank()) {
            return false;
        }
        StringBuilder command = new StringBuilder("mkdir -p ").append(quote(dir));
        for (Map.Entry<String, String> entry : pathToUrl.entrySet()) {
            String path = entry.getKey();
            String part = path + ".part";
            command.append(" && { [ -s ").append(quote(path)).append(" ] || { python3 -c ")
                    .append(quote(DOWNLOAD_SNIPPET)).append(' ').append(quote(entry.getValue()))
                    .append(' ').append(quote(part))
                    .append(" && mv ").append(quote(part)).append(' ').append(quote(path))
                    .append(" || { rm -f ").append(quote(part)).append("; false; }; }; }");
        }
        for (String path : pathToUrl.keySet()) {
            command.append(" && [ -s ").append(quote(path)).append(" ]")
                    .append(" && [ $(wc -c < ").append(quote(path)).append(") -le ")
                    .append(maxBytes).append(" ]");
        }
        try {
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), command.toString());
            boolean ready = result.exitCode() != null && result.exitCode() == 0;
            if (!ready) {
                log.warn("[acp] 附件下载未完成 sessionNum={} exitCode={}", sessionNum, result.exitCode());
            }
            return ready;
        } catch (Exception ex) {
            log.warn("[acp] 附件下载命令失败 sessionNum={}: {}", sessionNum, ex.getMessage());
            return false;
        }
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
        long deadline = System.currentTimeMillis() + acpRunProperties.getBridgeStartTimeout().toMillis();
        startBridge(instanceId, sessionNum, env, root);
        while (System.currentTimeMillis() < deadline) {
            if (bridgeReady(instanceId, sessionNum, env, root)) {
                return;
            }
            sleep(BRIDGE_POLL_MILLIS);
        }
        throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                "ACP 桥启动超时(" + acpRunProperties.getBridgeStartTimeout().toSeconds() + "s)"
                        + tail(readLogTail(instanceId, sessionNum, env, root)));
    }

    /**
     * 拉起桥进程。已在运行且脚本指纹一致则跳过，避免重复起进程抢端口；
     * 脚本已升级则淘汰旧进程重启，否则热修对已运行的沙箱永远不生效。
     */
    private void startBridge(String instanceId, String sessionNum, Map<String, String> env, String root) {
        // flock + 锁内判重：预热与首问并发时只会有一个桥，且不会删掉已就绪桥的端口文件。
        // 指纹取不到（缺少 sha256sum/python3）时退回"存活即复用"，不误杀健康进程。
        String pid = "$(cat " + AcpWorkspaceLayout.PID_FILE + ")";
        String inner = "running=$(cat " + AcpWorkspaceLayout.RUNNING_HASH_FILE + " 2>/dev/null);"
                + "expected=$(sha256sum " + AcpWorkspaceLayout.BRIDGE_SCRIPT + " 2>/dev/null);"
                + "expected=${expected%% *};"
                + "if [ -z \"$expected\" ]; then expected=$(python3 -c \"import hashlib,sys;"
                + "print(hashlib.sha256(open(sys.argv[1],'rb').read()).hexdigest())\" "
                + AcpWorkspaceLayout.BRIDGE_SCRIPT + " 2>/dev/null); fi;"
                + "if [ -f " + AcpWorkspaceLayout.PID_FILE + " ] && kill -0 " + pid + " 2>/dev/null; then"
                + " if [ -z \"$expected\" ] || [ \"$running\" = \"$expected\" ]; then exit 0; fi;"
                + " fi;"
                + "if [ -f " + AcpWorkspaceLayout.PID_FILE + " ] && kill -0 " + pid + " 2>/dev/null"
                + " && grep -qaF " + AcpWorkspaceLayout.BRIDGE_SCRIPT
                + " /proc/" + pid + "/cmdline 2>/dev/null; then kill " + pid + " 2>/dev/null || true; fi;"
                + " rm -f " + AcpWorkspaceLayout.PORT_FILE + " " + AcpWorkspaceLayout.RUNNING_HASH_FILE + ";"
                + " " + daemonize(AcpWorkspaceLayout.BRIDGE_SCRIPT);
        String command = "cd " + quote(root)
                + " && flock -n " + LOCK_FILE + " -c " + quote(inner) + " || true";
        try {
            execBridge.exec(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(), command);
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "ACP 桥拉起失败: " + ex.getMessage());
        }
    }

    /**
     * 桥是否就绪：端口文件已写入非空内容。
     */
    private boolean bridgeReady(String instanceId, String sessionNum, Map<String, String> env, String root) {
        String command = "cd " + quote(root) + " && [ -s " + AcpWorkspaceLayout.PORT_FILE + " ] && exit 0; exit 1";
        try {
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), command);
            return result.exitCode() != null && result.exitCode() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * 读取桥日志尾部，用于失败时给出可诊断信息。
     */
    private String readLogTail(String instanceId, String sessionNum, Map<String, String> env, String root) {
        String command = "cd " + quote(root) + " && tail -n 20 " + AcpWorkspaceLayout.LOG_FILE + " 2>/dev/null";
        try {
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), command);
            String output = result.stdout() == null ? "" : result.stdout().trim();
            return output.isEmpty() ? "" : ": " + tail(output);
        } catch (Exception ex) {
            return "";
        }
    }

    /**
     * 以双重 fork 方式后台拉起脚本。
     * <p>
     * envd 的 {@code Process/Start} 只有在后台进程完全脱离 pty 后才结束响应；
     * {@code nohup}/{@code setsid} 仍会让连接挂住（已实测），必须再 fork 一次由 init 收养，
     * 否则一次 exec 会一直阻塞到桥退出。
     *
     * @param script 脚本相对路径
     * @return shell 片段
     */
    static String daemonize(String script) {
        String py = "import os,sys;"
                + "pid=os.fork();"
                + "pid and os._exit(0);"
                + "os.setsid();"
                + "pid=os.fork();"
                + "pid and os._exit(0);"
                + "os.execv(sys.executable,[sys.executable,'-u','" + script + "'])";
        return "python3 -c \"" + py + "\" </dev/null >/dev/null 2>&1 &";
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 跑一轮：逐行回调桥输出的帧。
     * <p>
     * 时间语义在容器内的 turn 脚本与桥里执行：这里只下发心跳、空闲与最大时长配置。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     * @param onLine     行回调
     */
    public void runTurn(String instanceId, String sessionNum, Map<String, String> env, String root,
                        Consumer<String> onLine) {
        long heartbeat = Math.max(5, acpRunProperties.getTurnHeartbeatInterval().toSeconds());
        long readTimeout = Math.max(60, heartbeat * 3);
        // pushWorkspace 无法设 mode；turn 含密钥，跑轮前收敛为 600
        String command = "cd " + quote(root)
                + " && chmod 600 " + AcpWorkspaceLayout.ENV_TURN_FILE
                + " " + AcpWorkspaceLayout.ENV_TURN_SH_FILE + " 2>/dev/null || true"
                + " && ACP_TURN_READ_TIMEOUT_SECONDS=" + readTimeout
                + " ACP_TURN_IDLE_TIMEOUT_SECONDS=" + Math.max(0, acpRunProperties.getTurnIdleTimeout().toSeconds())
                + " ACP_TURN_MAX_DURATION_SECONDS=" + Math.max(60, acpRunProperties.getTurnMaxDuration().toSeconds())
                + " ACP_TURN_HEARTBEAT_INTERVAL_SECONDS=" + heartbeat
                + " ACP_HITL_TIMEOUT_SECONDS=" + Math.max(60, acpRunProperties.getHitlTimeout().toSeconds())
                + " python3 -u .agentops-acp-turn.py";
        StringBuilder buffer = new StringBuilder();
        java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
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
                                    if (line.startsWith("END\t") || line.startsWith("ERR\t")) {
                                        ended.set(true);
                                    }
                                    onLine.accept(line);
                                }
                            }
                        }
                    });
        } catch (Exception ex) {
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "ACP 执行失败: " + ex.getMessage());
        }
        // execStreaming 的回调可能晚于方法返回，等结束标记再判定
        long deadline = System.currentTimeMillis() + 5000;
        while (!ended.get() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (buffer) {
            if (!buffer.isEmpty()) {
                onLine.accept(buffer.toString());
            }
        }
        if (!ended.get()) {
            // 轮次脚本异常退出或桥未应答：必须失败，不能产出空结果
            throw new BusinessException(BizCode.SYSTEM_BUSY.getCode(),
                    "ACP 轮次未正常结束（桥未返回 END/ERR）");
        }
    }

    /**
     * 清理本轮含密钥的 turn 环境文件（JSON + shell）。
     * <p>
     * 用于 {@code ensureBridge}/{@code runTurn} 异常路径；桥 turn {@code finally} 作正常结束兜底。
     * 幂等：文件不存在不报错。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     */
    public void cleanupTurnEnvFiles(String instanceId, String sessionNum, Map<String, String> env, String root) {
        if (instanceId == null || instanceId.isBlank()) {
            return;
        }
        String command = "cd " + quote(root) + " && rm -f "
                + AcpWorkspaceLayout.ENV_TURN_FILE + " " + AcpWorkspaceLayout.ENV_TURN_SH_FILE;
        try {
            execBridge.exec(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(), command);
        } catch (Exception ex) {
            log.warn("[acp] turn env cleanup failed sessionNum={}: {}", sessionNum, ex.getMessage());
        }
    }

    /**
     * 取消当前轮：让桥向引擎发 session/cancel。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     */
    public void cancel(String instanceId, String sessionNum, Map<String, String> env, String root) {
        runControl(instanceId, sessionNum, env, root, "--cancel", null);
    }

    /**
     * 回推 HITL 答案。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     * @param corrId     桥侧请求编号
     * @param action     submit / cancel
     * @param values     表单值
     */
    public void reply(String instanceId, String sessionNum, Map<String, String> env, String root,
                      String corrId, String action, Map<String, Object> values) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("corrId", corrId);
        payload.put("action", action == null ? "submit" : action);
        payload.put("values", values == null ? Map.of() : values);
        try {
            runControl(instanceId, sessionNum, env, root, "--reply",
                    objectMapper.writeValueAsString(payload));
        } catch (Exception ex) {
            log.warn("[acp] 回推表单失败 corrId={}: {}", corrId, ex.getMessage());
        }
    }

    /**
     * 桥当前会话是否为新建（引擎侧无历史上下文）。
     * <p>
     * 新建时平台需要把历史回灌进本轮 prompt，否则 Agent 会失忆。
     *
     * @param instanceId 沙箱实例
     * @param sessionNum 会话编号
     * @param env        执行环境
     * @param root       工作区根目录
     * @return 是否新建会话；查询失败按新建处理（宁可多带一次历史）
     */
    public boolean sessionIsNew(String instanceId, String sessionNum, Map<String, String> env, String root) {
        String command = "cd " + quote(root) + " && python3 -u "
                + AcpWorkspaceLayout.TURN_SCRIPT + " --state";
        try {
            OpenSandboxCommandResult result = execBridge.exec(instanceId, sessionNum, env,
                    sandboxProperties.getTtlMinutes(), command);
            String stdout = result.stdout() == null ? "" : result.stdout();
            return stdout.contains("\"sessionNew\": true") || stdout.contains("\"sessionNew\":true");
        } catch (Exception ex) {
            log.warn("[acp] 查询会话状态失败，按新建处理: {}", ex.getMessage());
            return true;
        }
    }

    private void runControl(String instanceId, String sessionNum, Map<String, String> env, String root,
                            String flag, String payload) {
        StringBuilder command = new StringBuilder("cd ").append(quote(root))
                .append(" && python3 -u ").append(AcpWorkspaceLayout.TURN_SCRIPT).append(' ').append(flag);
        if (payload != null) {
            command.append(' ').append(quote(payload));
        }
        try {
            execBridge.exec(instanceId, sessionNum, env, sandboxProperties.getTtlMinutes(),
                    command.toString());
        } catch (Exception ex) {
            log.warn("[acp] 控制指令 {} 失败: {}", flag, ex.getMessage());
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
