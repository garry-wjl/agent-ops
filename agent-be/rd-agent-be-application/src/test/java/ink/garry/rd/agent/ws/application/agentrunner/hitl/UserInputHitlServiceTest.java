package ink.garry.rd.agent.ws.application.agentrunner.hitl;

import ink.garry.rd.agent.ws.client.agentrunner.UserInputRespondParam;
import ink.garry.rd.agent.ws.facade.exception.BusinessException;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserInputHitlServiceTest {

    private UserInputHitlService service;

    @BeforeEach
    void setUp() {
        service = new UserInputHitlService();
    }

    @Test
    @DisplayName("submit 唤醒 await 并生成 ToolResult")
    void submit_wakesAwait() throws Exception {
        ToolUseBlock tool = ToolUseBlock.builder()
                .id("call-1")
                .name(RequestUserInputTool.NAME)
                .input(Map.of("title", "t", "fields", java.util.List.of()))
                .build();
        UserInputHitlService.Pending pending = service.register(
                "SES1", "RUN1", "reply-1", tool, Map.of("form_id", "f1", "title", "t"));

        AtomicReference<UserInputHitlService.Answer> answerRef = new AtomicReference<>();
        Thread waiter = new Thread(() -> answerRef.set(
                service.awaitAnswer(pending.getRequestId()).block()));
        waiter.start();
        Thread.sleep(50);

        UserInputRespondParam p = new UserInputRespondParam();
        p.setRequestId(pending.getRequestId());
        p.setRunId("RUN1");
        p.setSessionNum("SES1");
        p.setAction("submit");
        p.setValues(Map.of("name", "garry"));
        service.respond(p);

        waiter.join(TimeUnit.SECONDS.toMillis(3));
        assertThat(answerRef.get()).isNotNull();
        assertThat(answerRef.get().getAction()).isEqualTo("submit");
        assertThat(answerRef.get().getValues()).containsEntry("name", "garry");
        ToolResultBlock result = UserInputHitlService.toToolResult(pending, answerRef.get());
        assertThat(result.getId()).isEqualTo("call-1");
        assertThat(result.getName()).isEqualTo(RequestUserInputTool.NAME);
    }

    @Test
    @DisplayName("cancel 写入 cancelled 状态")
    void cancel_buildsCancelledPayload() {
        ToolUseBlock tool = ToolUseBlock.builder()
                .id("call-2")
                .name(RequestUserInputTool.NAME)
                .input(Map.of())
                .build();
        UserInputHitlService.Pending pending = service.register(
                "SES1", "RUN1", "reply-1", tool, Map.of("form_id", "f1"));
        UserInputHitlService.Answer answer = UserInputHitlService.Answer.builder()
                .requestId(pending.getRequestId())
                .action("cancel")
                .values(Map.of())
                .build();
        ToolResultBlock result = UserInputHitlService.toToolResult(pending, answer);
        String text = result.getOutput().get(0).toString();
        assertThat(text).contains("cancelled");
        assertThat(text).contains("user_cancelled");
    }

    @Test
    @DisplayName("用户取消本轮：唤醒该 run 上所有挂起表单，其它 run 不受影响")
    void cancelByRunId_wakesOnlyThatRun() throws Exception {
        ToolUseBlock tool = ToolUseBlock.builder()
                .id("call-3")
                .name(RequestUserInputTool.NAME)
                .input(Map.of())
                .build();
        UserInputHitlService.Pending mine = service.register(
                "SES1", "RUN1", "reply-1", tool, Map.of());
        UserInputHitlService.Pending other = service.register(
                "SES1", "RUN2", "reply-2", tool, Map.of());

        AtomicReference<UserInputHitlService.Answer> mineRef = new AtomicReference<>();
        AtomicReference<UserInputHitlService.Answer> otherRef = new AtomicReference<>();
        Thread mineWaiter = new Thread(() -> mineRef.set(
                service.awaitAnswer(mine.getRequestId()).block()));
        Thread otherWaiter = new Thread(() -> otherRef.set(
                service.awaitAnswer(other.getRequestId()).block()));
        mineWaiter.start();
        otherWaiter.start();
        Thread.sleep(50);

        assertThat(service.cancelByRunId("RUN1")).isEqualTo(1);

        mineWaiter.join(TimeUnit.SECONDS.toMillis(3));
        assertThat(mineRef.get()).isNotNull();
        assertThat(mineRef.get().getAction()).isEqualTo("cancel");
        // 另一 run 的挂起仍在等待
        assertThat(otherRef.get()).isNull();
        assertThat(service.cancelByRunId("RUN-none")).isZero();
        assertThat(service.cancelByRunId(null)).isZero();
        // 收尾：释放另一个，避免线程残留
        service.cancelByRunId("RUN2");
        otherWaiter.join(TimeUnit.SECONDS.toMillis(3));
    }

    @Test
    @DisplayName("未知 requestId 抛业务异常")
    void respond_unknownRequest_throws() {
        UserInputRespondParam p = new UserInputRespondParam();
        p.setRequestId("nope");
        p.setAction("submit");
        assertThatThrownBy(() -> service.respond(p)).isInstanceOf(BusinessException.class);
    }
}
