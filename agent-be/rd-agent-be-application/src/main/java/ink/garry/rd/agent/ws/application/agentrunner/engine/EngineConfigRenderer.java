package ink.garry.rd.agent.ws.application.agentrunner.engine;

import ink.garry.rd.agent.ws.domain.agent.valueobject.AcpEngineProfile;

import java.util.Map;

/**
 * 配置面渲染器：把平台配置翻译成某个引擎能读的原生文件。
 * <p>
 * 每个引擎一个实现，只负责"写什么文件"，不关心会话生命周期、帧结构或通道选择。
 * 新增引擎时新增一个实现类即可，运行面与领域模型不变。
 */
public interface EngineConfigRenderer {

    /**
     * @return 该渲染器对应的引擎画像
     */
    AcpEngineProfile profile();

    /**
     * 渲染配置面文件。
     *
     * @param context 渲染入参
     * @return 相对会话工作区根的 路径 → 内容；不含运行面脚本
     */
    Map<String, String> render(EngineConfigContext context);

    /**
     * 引擎需要的额外环境变量（凭证等）。默认无。
     *
     * @param context 渲染入参
     * @return 环境变量表
     */
    default Map<String, String> env(EngineConfigContext context) {
        return Map.of();
    }
}
