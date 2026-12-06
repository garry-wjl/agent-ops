package ink.garry.rd.agent.ws.client.agentrunner;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 用户主动取消本轮调用参数（调试台 / Open 共用）。
 * <p>
 * JSON 主字段走 snake_case，同时兼容 camelCase（{@link JsonAlias}）。
 */
@Data
public class RunCancelParam {

    /** 要取消的 run 编号（run_started 事件回传） */
    @NotBlank(message = "runId 不能为空")
    @JsonProperty("run_id")
    @JsonAlias("runId")
    private String runId;
}
