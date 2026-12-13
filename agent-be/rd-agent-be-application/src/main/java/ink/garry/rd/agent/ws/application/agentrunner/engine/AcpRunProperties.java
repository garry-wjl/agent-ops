package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ACP 引擎接入配置（{@code app.agent-engine.acp.*}）。
 * <p>
 * 只做声明，不含运行时逻辑：命令、参数、环境、通道声明、沙箱模板都在这里描述，
 * 新增引擎时改配置即可，不改代码。
 */
@Data
@ConfigurationProperties(prefix = "app.agent-engine.acp")
public class AcpRunProperties {

    /** 是否启用 ACP 通道；关闭时全部回落私有 HTTP 通道（灰度开关） */
    private boolean enabled = false;

    /**
     * 未声明 transports 的兜底通道。
     * <p>
     * P1 阶段为 {@link EngineRunChannel#NATIVE_HTTP}（ACP 通道尚未交付）；
     * P3 交付后改配置为 {@link EngineRunChannel#ACP}，不允许在代码里隐式翻转。
     */
    private EngineRunChannel defaultTransport = EngineRunChannel.NATIVE_HTTP;

    /** 桥启动等待上限；覆盖引擎冷启动（本地模拟器下会明显变长） */
    private Duration bridgeStartTimeout = Duration.ofSeconds(60);

    /** 桥空闲退出时长；仅在无进行中轮次时生效，且存在未决表单请求时不参与计时 */
    private Duration bridgeIdleTimeout = Duration.ofMinutes(32);

    /**
     * 单轮空闲判死时长；0 表示关闭。
     * <p>
     * 长任务期间桥会持续发 PING，空闲判死只用于发现"桥活着但引擎彻底无响应"；
     * 默认关闭，避免长工具（可能数小时无输出）被误杀。
     */
    private Duration turnIdleTimeout = Duration.ZERO;

    /** 单轮绝对时长上限（兜底，到点按失败收尾） */
    private Duration turnMaxDuration = Duration.ofHours(24);

    /** 轮次保活心跳间隔；桥按该间隔向轮次客户端发 PING */
    private Duration turnHeartbeatInterval = Duration.ofSeconds(10);

    /** 表单追问等待超时 */
    private Duration hitlTimeout = Duration.ofMinutes(30);

    /** 子 Agent 后台收尾：连续无事件多久结束本轮（PING 不算业务活动） */
    private Duration subagentTailIdleTimeout = Duration.ofSeconds(30);

    /** 子 Agent 后台收尾：最长等待；到点强制结束，未完成的子 Agent 标记 detached */
    private Duration subagentTailMaxDuration = Duration.ofMinutes(10);

    /** 子 Agent 后台收尾：prompt 返回后的观察窗，用于补齐晚到的子会话事件；0=关闭 */
    private Duration subagentTailSettle = Duration.ofSeconds(3);

    /**
     * 图片附件注入方式。
     * <p>
     * {@link AttachmentTransport#FILE_LINK} 在沙箱本地落盘后以 {@code file://} resource_link 注入，
     * 失败时自动回退 {@link AttachmentTransport#BASE64}；{@code BASE64} 为兼容模式。
     */
    private AttachmentTransport attachmentTransport = AttachmentTransport.FILE_LINK;

    /** 附件在沙箱内的本地缓存目录；必须为绝对路径，且不要指向 OSS 工作区卷 */
    private String attachmentDir = "/tmp/agentops-attachments";

    /** 按画像声明的引擎配置，key 为画像的小写名（opencode / codebuddy / ...） */
    private Map<String, Profile> profiles = new LinkedHashMap<>();

    /** 附件注入方式。 */
    public enum AttachmentTransport {
        /** 沙箱内按预签名链接下载后以 file:// resource_link 注入 */
        FILE_LINK,
        /** 内联 Base64 图片块（兼容模式） */
        BASE64
    }

    /**
     * 取某个画像的配置。
     *
     * @param profile 引擎画像
     * @return 该画像的配置；未声明时返回空配置（命令为空，启动会失败并暴露问题）
     */
    public Profile profileOf(AcpEngineProfile profile) {
        if (profile == null) {
            return new Profile();
        }
        return profiles.getOrDefault(profile.name().toLowerCase(Locale.ROOT), new Profile());
    }

    /**
     * 单个画像的启动与通道声明。
     */
    @Data
    public static class Profile {

        /** 可执行文件名，需在沙箱 PATH 中 */
        private String command;

        /** 启动参数 */
        private List<String> args = new ArrayList<>();

        /** 额外环境变量 */
        private Map<String, String> env = new LinkedHashMap<>();

        /** 桥监听端口；0 表示由系统分配并回写 .agentops-acp.port */
        private int bridgePort;

        /** 沙箱模板名；为空时使用沙箱默认模板 */
        private String template;

        /** 能力 → 通道 的声明表；未声明的能力走 defaultTransport */
        private Map<String, EngineRunChannel> transports = new LinkedHashMap<>();

        /**
         * 取某个能力声明的通道。
         *
         * @param capability 能力名（平台统一词表，如 structuredOutput）
         * @return 声明的通道；未声明返回 {@code null}
         */
        public EngineRunChannel transportOf(String capability) {
            return capability == null ? null : transports.get(capability);
        }
    }
}
