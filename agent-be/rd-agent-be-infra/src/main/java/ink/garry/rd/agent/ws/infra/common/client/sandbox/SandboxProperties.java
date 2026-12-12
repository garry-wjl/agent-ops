package ink.garry.rd.agent.ws.infra.common.client.sandbox;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 远程沙箱接入参数，统一从 {@code application.yml} 的 {@code sandbox.*} 注入。
 * <p>
 * 安全约束：{@link #apiKey} 必须走 K8s Secret / 环境变量注入，禁止明文落 git。
 * <p>
 * {@link #provider}：
 * <ul>
 *   <li>{@code opensandbox} — 既有 OpenSandbox SDK（默认，兼容存量）；</li>
 *   <li>{@code acs} — ACS Agent Sandbox 容器版（E2B / ack-sandbox-manager）；</li>
 *   <li>{@code fast} — Agent Sandbox 极速版（E2B 托管协议，公网 API）。</li>
 * </ul>
 * 会话级 OSS subPath 隔离已下线：{@link OssWorkspace#enabled} 应保持 {@code false}。
 */
@Data
@ConfigurationProperties(prefix = "sandbox")
public class SandboxProperties {

    /**
     * 沙箱后端：{@code opensandbox}（默认）、{@code acs} 或 {@code fast}。
     * {@code sandbox.mock=true} 时强制走本机 Docker，忽略本字段。
     */
    private String provider = "opensandbox";

    /** 沙箱服务 API Key；仅注入，禁止序列化输出。 */
    private String apiKey;

    /**
     * 逻辑域名（不含协议）。
     * <p>OpenSandbox：网关 host。ACS：E2B domain（Host = {@code api.&#123;domain&#125;} /
     * {@code 49983-&#123;id&#125;.&#123;domain&#125;}）。
     */
    private String domain;

    /**
     * ACS 可选：manager 直连地址（host:port），本地 port-forward 用。
     * 空则 {@code &#123;protocol&#125;://api.&#123;domain&#125;}。
     */
    private String managerEndpoint;

    /**
     * ACS 可选：gateway 直连地址（host:port），本地 port-forward 用。
     * 空则 {@code &#123;protocol&#125;://&#123;domain&#125;}。
     */
    private String gatewayEndpoint;

    /** 网关协议，默认 {@code https}。 */
    private String protocol = "https";

    /** OpenSandbox 固定容器镜像。 */
    private String image = "opensandbox/code-interpreter:v1.0.2";

    /** ACS SandboxSet / E2B template 名，默认 {@code code-interpreter}。 */
    private String template = "code-interpreter";

    /** OpenCode 使用的沙箱模板，不替换默认 code-interpreter 池；也是规格模板未配置时的兜底。 */
    private String opencodeTemplate = "opencode";

    /** 1C2G 规格对应模板；空则回退 {@link #opencodeTemplate}。 */
    private String template1c2g = "opencode-1c2g";

    /** 2C4G 规格对应模板；空则回退 {@link #opencodeTemplate}。 */
    private String template2c4g = "opencode-2c4g";

    /** 4C8G 规格对应模板；空则回退 {@link #opencodeTemplate}。 */
    private String template4c8g = "opencode-4c8g";

    /**
     * 极速版：创建时挂载的 OSS 卷名（同 Team / Region）。
     * <p>为空则不挂载；仅 {@code provider=fast} 生效。
     */
    private String e2bVolumeName;

    /**
     * 极速版：OSS 卷在容器内的挂载路径，默认 {@code /home/user/workspace}。
     * <p>{@link #workspaceRoot} 未显式配置时，极速版用它作为工作区根。
     */
    private String e2bVolumeMountPath = "/home/user/workspace";

    /**
     * OpenCode HTTP serve 认证密码。
     * <p>
     * 需要与池内 Ready 实例的预启动配置保持一致，才能在领取后直接复用已启动的 server。
     */
    private String opencodeServerPassword = "agentops-opencode";

    /**
     * LoongSuite（Agent Loop）采集配置。
     * <p>
     * 模板构建阶段只安装 installer；运行时由 BE 把凭证注入沙箱进程，
     * 禁止把凭证写入模板、Agent 配置或工作区文件。
     */
    private LoongSuite loongsuite = new LoongSuite();

    /**
     * 是否启用 OpenCode 池级 provider 预热（按模型维度预领取并 dummy prompt）。
     * <p>
     * 开启后 BE 会按 {@link #opencodePoolWarmupModelNums} 维持温池；会话优先取已热实例，
     * 首问可跳过 provider 冷启动。功能语义不变。
     */
    private boolean opencodePoolWarmupEnabled = false;

    /**
     * 池级预热的模型资产编号列表（如 {@code MDL...}），按模型维度各维持若干温实例。
     */
    private List<String> opencodePoolWarmupModelNums = new ArrayList<>();

    /** 每个模型在温池中保留的实例数，默认 1。 */
    private int opencodePoolWarmupSizePerModel = 1;

    /** 温池补给调度间隔（毫秒），默认 20s。 */
    private long opencodePoolWarmupIntervalMs = 20_000L;

    /**
     * 容器内 workspace 根路径。空则按 {@link #provider} 自动选择：
     * ACS → {@code /home/user}（E2B 镜像用户家目录可写）；OpenSandbox → {@code /workspace}。
     */
    private String workspaceRoot;

    /**
     * 沙箱容器存活 TTL（分钟），默认 10。
     * <p>
     * 同时作为：① 容器创建时的 {@code timeout}；② Redis 会话→沙箱映射的过期时长；
     * ③ 会话活动时的续期窗口。会话静默超过该时长后容器由运行时自动回收。
     */
    private long ttlMinutes = 10L;

    /** 长任务期间续期间隔（秒），默认 60。 */
    private int keepAliveIntervalSeconds = 60;

    /**
     * 每次续期把容器到期时间推后的分钟数，默认 10，与 {@link #ttlMinutes} 对齐。
     * <p>
     * 该值同时是轮次结束后的空闲回收窗口：轮内每 {@link #keepAliveIntervalSeconds} 秒续一次，
     * 轮次结束停止续期，容器在最后一次续期后该时长到期。
     */
    private int renewalMinutes = 10;

    /** SDK HTTP 请求超时（秒），默认 30。 */
    private int requestTimeoutSeconds = 30;

    /** E2B 领取沙箱超时（秒）；应小于 {@link #requestTimeoutSeconds}，避免 manager 长时间不返回。 */
    private int e2bClaimTimeoutSeconds = 25;

    /** E2B 等待沙箱就绪超时（秒）。 */
    private int e2bWaitReadySeconds = 25;

    /**
     * 本地模式（{@code sandbox.mock=true}）是否用 Docker 替代远程沙箱。
     * <p>
     * {@code true}：本机 Docker 生命周期 + exec（需 Docker Desktop / daemon）；
     * {@code false}：按 {@link #provider} 走远程网关。禁止空实现。
     */
    private boolean mock = false;

    /**
     * 本地 Docker 沙箱镜像（仅 {@link #mock}=true 时生效）。
     * <p>默认 {@code ubuntu:22.04}（需含 sh/tar/base64）；可改为预拉取的 code-interpreter 镜像。
     */
    private String dockerImage = "ubuntu:22.04";

    /**
     * 本地 Docker 沙箱网络（仅 {@link #mock}=true 时生效）。
     * <p>默认 {@code none}：隔离外网，与 Harness 本地沙箱保持一致。
     * 需要在容器内真实调用模型时改为 {@code bridge}。
     */
    private String dockerNetwork = "none";

    /**
     * ACS HTTP 协议版本：{@code HTTP_2}（默认）或 {@code HTTP_1_1}。
     * <p>本地 kubernetes port-forward 通道对 h2c 升级支持不完整，偶发请求挂死，联调时置 HTTP_1_1。
     */
    private String httpVersion = "HTTP_2";

    /**
     * 原地 resize（仅 ACS，E2B {@code InplaceUpdate}）。
     * <p>默认关闭：开启后仅当目标规格落在边界内才下发 E2B metadata；
     * 越界不下发，避免沙箱卡在 {@code InplaceUpdating/dead} 把预热池打挂。
     */
    private InplaceResize inplaceResize = new InplaceResize();

    /**
     * LoongSuite collector 运行时配置。
     */
    @Data
    public static class LoongSuite {

        /** 是否启用运行时 collector；关闭时不向沙箱注入任何凭证。 */
        private boolean enabled = false;

        /** SLS API Key；只允许环境变量注入。 */
        @ToString.Exclude
        private String slsApiKey;

        /** CMS License Key；只允许环境变量注入。 */
        @ToString.Exclude
        private String cmsLicenseKey;
    }

    /** 原地 resize 开关与边界（默认按当前 0.5C/1Gi 预热池的 ACS 原地范围）。 */
    @Data
    public static class InplaceResize {

        /** 是否启用；默认关闭。 */
        private boolean enabled = false;

        /** 原地下限 CPU（核）；与 2C/4Gi 预热池一致。 */
        private BigDecimal minCpu = new BigDecimal("1");

        /** 原地上限 CPU（核）。 */
        private BigDecimal maxCpu = new BigDecimal("4");

        /** 原地下限内存（MB）。 */
        private int minMemoryMb = 2048;

        /** 原地上限内存（MB）。 */
        private int maxMemoryMb = 8192;
    }

    /**
     * 会话工作空间（已废弃：会话级 OSS subPath 隔离）。
     * <p>
     * 保持 {@code enabled=false}。会话内数据依赖「同会话复用同一沙箱实例」；
     * 跨会话持久化请用平台侧存储，不再按 session 挂 PVC。
     */
    private OssWorkspace oss = new OssWorkspace();

    /**
     * 会话工作空间卷配置（配置前缀仍为 {@code sandbox.oss}，兼容已有开关环境变量）。
     * @deprecated 会话级 OSS 隔离已移除；请保持 enabled=false。
     */
    @Data
    @Deprecated
    public static class OssWorkspace {

        /** 必须为 false（会话级 OSS 已下线） */
        private boolean enabled = false;

        /**
         * OpenSandbox 创建沙箱时引用的 PVC 名（同命名空间），例如 {@code agent-ops-workspace}。
         * <p>对应 API {@code volumes[].pvc.claimName}，且 {@code createIfNotExists=false}。
         */
        private String pvcClaimName;
    }

    /** 是否 ACS 容器版后端。 */
    public boolean isAcs() {
        return "acs".equalsIgnoreCase(provider);
    }

    /** 是否 Agent Sandbox 极速版后端。 */
    public boolean isFast() {
        return "fast".equalsIgnoreCase(provider);
    }

    /** 是否 OpenSandbox 后端（且非 mock）。 */
    public boolean isOpenSandbox() {
        return !mock && !isAcs() && !isFast();
    }

    /**
     * collector 需要注入沙箱进程的凭证环境；未启用或凭证为空时返回空表。
     */
    public Map<String, String> loongsuiteEnv() {
        if (loongsuite == null || !loongsuite.isEnabled()) {
            return Map.of();
        }
        Map<String, String> env = new LinkedHashMap<>();
        if (loongsuite.getSlsApiKey() != null && !loongsuite.getSlsApiKey().isBlank()) {
            env.put("LOONGSUITE_SLS_API_KEY", loongsuite.getSlsApiKey().trim());
        }
        if (loongsuite.getCmsLicenseKey() != null && !loongsuite.getCmsLicenseKey().isBlank()) {
            env.put("LOONGSUITE_PILOT_CMS_LICENSE_KEY", loongsuite.getCmsLicenseKey().trim());
        }
        return env;
    }

    /**
     * 把 LoongSuite 凭证叠加到一次性的沙箱执行环境；无凭证时原样返回，避免改动调用方 map。
     */
    public Map<String, String> withLoongsuiteEnv(Map<String, String> env) {
        Map<String, String> credentials = loongsuiteEnv();
        if (credentials.isEmpty()) {
            return env;
        }
        Map<String, String> merged = new LinkedHashMap<>(env == null ? Map.of() : env);
        merged.putAll(credentials);
        return merged;
    }

    /**
     * 按三档规格解析沙箱模板：仅精确匹配 1C2G / 2C4G / 4C8G；
     * 非预设规格或对应模板未配置时返回 {@code fallback}。
     */
    public String resolveSandboxTemplate(BigDecimal cpu, Integer memoryMb, String fallback) {
        if (cpu == null || memoryMb == null || memoryMb <= 0) {
            return fallback;
        }
        String configured;
        if (cpu.compareTo(BigDecimal.ONE) == 0 && memoryMb == 2048) {
            configured = template1c2g;
        } else if (cpu.compareTo(new BigDecimal("2")) == 0 && memoryMb == 4096) {
            configured = template2c4g;
        } else if (cpu.compareTo(new BigDecimal("4")) == 0 && memoryMb == 8192) {
            configured = template4c8g;
        } else {
            return fallback;
        }
        return configured == null || configured.isBlank() ? fallback : configured.trim();
    }

    /**
     * 解析容器内 workspace 根：显式配置优先；否则极速版用 OSS 挂载路径，
     * ACS 用 {@code /home/user}，其余用 {@code /workspace}。
     */
    public String resolveWorkspaceRoot() {
        if (workspaceRoot != null && !workspaceRoot.isBlank()) {
            return workspaceRoot.trim();
        }
        if (isFast()) {
            if (e2bVolumeMountPath != null && !e2bVolumeMountPath.isBlank()) {
                return e2bVolumeMountPath.trim();
            }
            return "/home/user";
        }
        return isAcs() ? "/home/user" : "/workspace";
    }
}
