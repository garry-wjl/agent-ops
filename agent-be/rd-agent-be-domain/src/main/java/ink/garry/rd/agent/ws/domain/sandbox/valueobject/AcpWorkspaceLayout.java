package ink.garry.rd.agent.ws.domain.sandbox.valueobject;

/**
 * ACP 会话目录布局：只表达平台在会话工作区里约定的文件名，不含任何逻辑。
 * <p>
 * 分两类：
 * <ul>
 *   <li>配置面文件：由平台按引擎格式写入，引擎自行读取；</li>
 *   <li>运行面文件：桥与轮次客户端使用，平台不解析其内容。</li>
 * </ul>
 * 引擎原生配置文件（opencode.json、AGENTS.md 等）文件名与格式因引擎而异，
 * 由各引擎的配置渲染器决定，不属于本布局。
 */
public final class AcpWorkspaceLayout {

    /** 前缀约束：平台自管文件统一使用该前缀 */
    public static final String PREFIX = ".agentops-";

    /**
     * 运行面：引擎持久化数据目录，XDG_DATA_HOME 指向该目录，使会话库随工作区卷持久化。
     */
    public static final String DATA_DIR = ".agentops-data";

    /** 配置面：引擎/模型/能力快照 */
    public static final String ENGINE_FILE = ".agentops-engine.json";
    /** 配置面：本轮渲染后的完整提示词 */
    public static final String PROMPT_FILE = ".agentops-prompt.txt";
    /** 配置面：结构化输出 Schema，空表示本轮不要求 */
    public static final String SCHEMA_FILE = ".agentops-schema.json";
    /** 配置面：模型凭证，不出现在命令行 */
    public static final String MODEL_KEY_FILE = ".agentops-model-key";
    /** 配置面：会话环境变量 */
    public static final String ENV_FILE = ".agentops-env";
    /** 配置面：本轮环境变量（runId、modelId 等每轮变化的值） */
    public static final String ENV_TURN_FILE = ".agentops-env.turn";
    /**
     * 配置面：本轮环境变量的 shell 可 source 形态（含密钥映射，轮末须清理）。
     * <p>
     * 与 {@link #ENV_TURN_FILE} 同源；供 {@link #EXEC_WRAPPER} 在脚本执行前注入进程环境。
     */
    public static final String ENV_TURN_SH_FILE = ".agentops-env.turn.sh";
    /**
     * 运行面：统一脚本包装入口（无密钥，可跨轮保留）。
     * <p>
     * 约定调用：{@code bash .agentops-exec.sh <cmd...>}，不依赖可执行位。
     */
    public static final String EXEC_WRAPPER = ".agentops-exec.sh";
    /** 配置面：Skill 落盘目录 */
    public static final String SKILLS_DIR = ".agentops-skills";
    /**
     * 运行面：Skill 文件树指纹。
     * <p>
     * 引擎（如 OpenCode）在进程启动时扫描 Skill 目录并永久缓存，仅重建会话不会重扫；
     * 桥据此判断技能是否在引擎启动后发生变化，必要时重启引擎。
     */
    public static final String SKILLS_STAMP_FILE = ".agentops-skills.sha";

    /**
     * 工作区文件的二进制内容前缀：值为该前缀 + Base64 串，落盘时必须解码为原始字节。
     * <p>
     * 用 NUL 开头避免与普通文本内容冲突（文本文件不会以 NUL 开头）。
     */
    public static final String BINARY_CONTENT_PREFIX = "\u0000b64:";

    /** 运行面：桥守护脚本 */
    public static final String BRIDGE_SCRIPT = ".agentops-acp-bridge.py";
    /** 运行面：每轮客户端脚本 */
    public static final String TURN_SCRIPT = ".agentops-acp-turn.py";
    /** 运行面：桥进程号，用于判断是否已在运行 */
    public static final String PID_FILE = ".agentops-acp.pid";
    /** 运行面：运行中桥脚本的指纹，用于升级后淘汰旧桥 */
    public static final String RUNNING_HASH_FILE = ".agentops-acp.running.sha";
    /** 运行面：桥监听端口号 */
    public static final String PORT_FILE = ".agentops-acp.port";
    /** 运行面：桥的一次性访问令牌 */
    public static final String TOKEN_FILE = ".agentops-acp.token";
    /** 运行面：引擎会话编号持久化 */
    public static final String SESSION_FILE = ".agentops-acp-session";
    /** 运行面：桥与引擎的 stderr */
    public static final String LOG_FILE = ".agentops-acp.log";

    private AcpWorkspaceLayout() {
    }

    /**
     * 判断是否属于运行面文件（用于"配置未变则跳过重写"）。
     *
     * @param name 文件名
     * @return 是否为运行面文件
     */
    public static boolean isRuntimeFile(String name) {
        if (name == null) {
            return false;
        }
        return BRIDGE_SCRIPT.equals(name)
                || TURN_SCRIPT.equals(name)
                || PID_FILE.equals(name)
                || RUNNING_HASH_FILE.equals(name)
                || PORT_FILE.equals(name)
                || TOKEN_FILE.equals(name)
                || SESSION_FILE.equals(name)
                || SKILLS_STAMP_FILE.equals(name)
                || LOG_FILE.equals(name);
    }

    /**
     * 判断是否为平台自管文件（需要带统一前缀）。
     *
     * @param name 文件名
     * @return 是否符合前缀约束
     */
    public static boolean isPlatformFile(String name) {
        return name != null && name.startsWith(PREFIX);
    }
}
