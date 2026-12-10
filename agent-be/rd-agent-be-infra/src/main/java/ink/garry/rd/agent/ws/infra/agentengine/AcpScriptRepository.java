package ink.garry.rd.agent.ws.infra.agentengine;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Repository;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 容器内 ACP 运行时脚本仓库。
 * <p>
 * 脚本随包发布，按需读取；内容为纯静态模板，不含凭证。
 */
@Slf4j
@Repository
public class AcpScriptRepository {

    private static final String BRIDGE = "agentengine/acp-bridge.py.tpl";
    private static final String TURN = "agentengine/acp-turn.py.tpl";
    private static final String EXEC_WRAPPER = "agentengine/acp-exec.sh.tpl";

    /**
     * @return 桥守护脚本
     */
    public String bridgeScript() {
        return read(BRIDGE);
    }

    /**
     * @return 单轮客户端脚本
     */
    public String turnScript() {
        return read(TURN);
    }

    /**
     * 统一脚本包装入口（无密钥，ACP / Native 共用）。
     *
     * @return {@code bash .agentops-exec.sh} 包装脚本内容
     */
    public String execWrapperScript() {
        return read(EXEC_WRAPPER);
    }

    private String read(String resource) {
        try (InputStream stream = AcpScriptRepository.class.getClassLoader().getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IllegalStateException("ACP 脚本缺失: " + resource);
            }
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("ACP 脚本读取失败: " + resource, ex);
        }
    }
}
