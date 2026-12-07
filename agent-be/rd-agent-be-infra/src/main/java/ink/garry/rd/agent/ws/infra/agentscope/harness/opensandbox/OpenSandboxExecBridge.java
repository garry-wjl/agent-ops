package ink.garry.rd.agent.ws.infra.agentscope.harness.opensandbox;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * OpenSandbox 会话执行桥：把 Harness 沙箱的 exec / 写文件能力接到平台既有会话复用链路。
 * <p>
 * <b>分层约束</b>：本接口落在 infra，避免 Harness SPI 依赖 application 的 {@code SandboxRunner}。
 * 应用层在装配 {@link OpenSandboxFilesystemSpec} 时注入实现，典型写法为
 * {@code obtainSession} + {@code runInSession} / {@code files().writeFile}。
 */
public interface OpenSandboxExecBridge {

    /**
     * 执行前解析可用 instanceId：探活续期，死亡则按资产重建。
     * <p>
     * 默认原样返回 {@code instanceId}；生产桥接会走会话绑定服务。
     *
     * @param instanceId 调用方持有的实例 id
     * @param sessionNum 平台会话编号
     * @param sandboxNum 沙箱资产编号（重建用，可空）
     * @param agentNum   Agent 编号（会话卷挂载用，可空）
     * @return 可用 instanceId（可能已换成新容器）
     */
    default String resolveInstanceId(
            String instanceId, String sessionNum, String sandboxNum, String agentNum) {
        return instanceId;
    }

    /**
     * 在指定容器的会话级 bash 中执行一条命令。
     *
     * @param instanceId OpenSandbox 容器实例 id
     * @param sessionNum 平台会话编号（bash session 复用键）
     * @param env        会话环境变量（可空）
     * @param ttlMinutes session 映射滑动 TTL（分钟）
     * @param command    完整 shell 命令
     * @return 退出码与 stdout/stderr
     * @throws Exception 连接 / 执行失败时上抛
     */
    OpenSandboxCommandResult exec(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String command)
            throws Exception;

    /**
     * 执行命令，并在标准输出到达时回调。默认等命令结束后一次交出全部输出。
     *
     * @param onStdout 每段标准输出
     */
    default void execStreaming(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String command,
            Consumer<String> onStdout)
            throws Exception {
        OpenSandboxCommandResult result = exec(instanceId, sessionNum, env, ttlMinutes, command);
        if (result.stdout() != null && !result.stdout().isEmpty()) {
            onStdout.accept(result.stdout());
        }
    }

    /**
     * 向容器写入 UTF-8 文本文件（不存在则创建，存在则覆盖）。
     * <p>
     * workspace 投影 hydrate（tar+base64）依赖本方法落盘中间文件。
     *
     * @param instanceId   OpenSandbox 容器实例 id
     * @param sessionNum   平台会话编号
     * @param env          会话环境变量（可空）
     * @param ttlMinutes   session 映射滑动 TTL（分钟）
     * @param absolutePath 容器内绝对路径
     * @param utf8Content  文本内容
     * @throws Exception 写入失败时上抛
     */
    void writeTextFile(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String absolutePath,
            String utf8Content)
            throws Exception;

    /**
     * 向容器写入二进制文件（不存在则创建，存在则覆盖）。
     * <p>
     * 默认实现：先把 Base64 写入 {@code /tmp} 中间文件，再 exec {@code base64 -d} 解码到目标路径。
     * provider 若有原生字节写入能力可覆写。
     *
     * @param instanceId   OpenSandbox 容器实例 id
     * @param sessionNum   平台会话编号
     * @param env          会话环境变量（可空）
     * @param ttlMinutes   session 映射滑动 TTL（分钟）
     * @param absolutePath 容器内绝对路径
     * @param content      原始字节
     * @throws Exception 写入失败时上抛
     */
    default void writeBinaryFile(
            String instanceId,
            String sessionNum,
            Map<String, String> env,
            long ttlMinutes,
            String absolutePath,
            byte[] content)
            throws Exception {
        if (content == null || content.length == 0) {
            writeTextFile(instanceId, sessionNum, env, ttlMinutes, absolutePath, "");
            return;
        }
        String tmp = "/tmp/agentops_bin_" + UUID.randomUUID().toString().replace("-", "") + ".b64";
        writeTextFile(instanceId, sessionNum, env, ttlMinutes, tmp,
                Base64.getEncoder().encodeToString(content));
        StringBuilder cmd = new StringBuilder();
        int slash = absolutePath.lastIndexOf('/');
        if (slash > 0) {
            cmd.append("mkdir -p ").append(shellQuote(absolutePath.substring(0, slash))).append(" && ");
        }
        cmd.append("base64 -d ").append(shellQuote(tmp))
                .append(" > ").append(shellQuote(absolutePath))
                .append(" ; rm -f ").append(shellQuote(tmp));
        OpenSandboxCommandResult result = exec(instanceId, sessionNum, env, ttlMinutes, cmd.toString());
        if (result.normalizedExitCode() != 0) {
            throw new IllegalStateException("写二进制文件失败 " + absolutePath + ": " + result.safeStderr());
        }
    }

    /** 单引号包裹 shell 参数，防止路径中的空格/特殊字符破坏命令。 */
    private static String shellQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }
}
