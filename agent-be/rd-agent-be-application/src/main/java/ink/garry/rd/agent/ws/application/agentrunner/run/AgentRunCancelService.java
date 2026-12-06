package ink.garry.rd.agent.ws.application.agentrunner.run;

import cn.hutool.core.util.StrUtil;
import ink.garry.rd.agent.ws.application.agent.AgentQueryService;
import ink.garry.rd.agent.ws.application.agentrunner.hitl.UserInputHitlService;
import ink.garry.rd.agent.ws.client.agent.dto.AgentDTO;
import ink.garry.rd.agent.ws.client.common.BizCode;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 用户主动取消本轮调用。
 * <p>
 * run 与 HTTP 订阅解耦，客户端断开不会停跑，因此取消必须显式打点：
 * 先写跨实例可见的取消标志，再释放本实例句柄与挂起的 HITL 表单。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgentRunCancelService {

    private final AgentRunEventStore eventStore;
    private final AgentRunCancelRegistry cancelRegistry;
    private final UserInputHitlService userInputHitlService;
    private final AgentQueryService agentQueryService;

    /**
     * 开放接口取消：run 必须归属秘钥绑定的 Agent。
     *
     * @param runId    run 编号
     * @param agentNum 秘钥归属 Agent 编号
     */
    public void cancelForAgent(String runId, String agentNum) {
        String id = normalize(runId);
        AgentRunEventStore.AgentRunMeta meta = requireRunning(id);
        if (StrUtil.isBlank(agentNum) || !agentNum.equals(meta.agentNum())) {
            throw new BusinessException(BizCode.API_KEY_AGENT_MISMATCH.getCode(), "秘钥与该 Agent 不匹配");
        }
        doCancel(id);
    }

    /**
     * 调试台取消：run 归属的 Agent 必须在当前工作空间内。
     *
     * @param runId        run 编号
     * @param workspaceNum 当前工作空间编号，可空（无空间上下文时不做空间校验）
     */
    public void cancelForWorkspace(String runId, String workspaceNum) {
        String id = normalize(runId);
        AgentRunEventStore.AgentRunMeta meta = requireRunning(id);
        if (StrUtil.isNotBlank(workspaceNum)) {
            AgentDTO agent = agentQueryService.findAgentByNum(meta.agentNum());
            if (agent != null && StrUtil.isNotBlank(agent.getWorkspaceNum())
                    && !workspaceNum.equals(agent.getWorkspaceNum())) {
                throw new BusinessException(BizCode.FORBIDDEN.getCode(), "无权访问该空间的 Agent");
            }
        }
        doCancel(id);
    }

    private static String normalize(String runId) {
        if (StrUtil.isBlank(runId)) {
            throw new BusinessException(BizCode.INVALID_PARAM.getCode(), "runId 不能为空");
        }
        return runId.trim();
    }

    private AgentRunEventStore.AgentRunMeta requireRunning(String runId) {
        AgentRunEventStore.AgentRunMeta meta = eventStore.getMeta(runId)
                .orElseThrow(() -> new BusinessException(
                        BizCode.RUN_NOT_FOUND.getCode(), BizCode.RUN_NOT_FOUND.getMessage()));
        if (meta.status().terminal()) {
            throw new BusinessException(BizCode.RUN_NOT_RUNNING.getCode(), BizCode.RUN_NOT_RUNNING.getMessage());
        }
        return meta;
    }

    private void doCancel(String runId) {
        eventStore.requestCancel(runId);
        userInputHitlService.cancelByRunId(runId);
        boolean local = cancelRegistry.cancel(runId);
        log.info("[AgentRunCancel] cancel requested runId={} localHandled={}", runId, local);
    }
}
