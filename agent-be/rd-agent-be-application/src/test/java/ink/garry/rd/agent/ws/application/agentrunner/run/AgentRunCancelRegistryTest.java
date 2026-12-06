package ink.garry.rd.agent.ws.application.agentrunner.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 本实例取消句柄表：登记 / 取消 / 注销。
 */
class AgentRunCancelRegistryTest {

    @Test
    void cancelRunsRegisteredHandleOnce() {
        AgentRunCancelRegistry registry = new AgentRunCancelRegistry();
        AtomicInteger calls = new AtomicInteger();
        registry.register("RUN1", calls::incrementAndGet);

        assertThat(registry.cancel("RUN1")).isTrue();
        assertThat(calls).hasValue(1);
        // 句柄已移除，重复取消不再触发
        assertThat(registry.cancel("RUN1")).isFalse();
        assertThat(calls).hasValue(1);
    }

    @Test
    void unregisterDropsHandle() {
        AgentRunCancelRegistry registry = new AgentRunCancelRegistry();
        AtomicInteger calls = new AtomicInteger();
        registry.register("RUN1", calls::incrementAndGet);
        registry.unregister("RUN1");

        assertThat(registry.cancel("RUN1")).isFalse();
        assertThat(calls).hasValue(0);
    }

    @Test
    void unknownRunIsNotCancelled() {
        AgentRunCancelRegistry registry = new AgentRunCancelRegistry();
        assertThat(registry.cancel("RUN-none")).isFalse();
        assertThat(registry.cancel(null)).isFalse();
        assertThat(registry.cancel(" ")).isFalse();
    }

    @Test
    void throwingHandleDoesNotPropagate() {
        AgentRunCancelRegistry registry = new AgentRunCancelRegistry();
        registry.register("RUN1", () -> {
            throw new IllegalStateException("boom");
        });
        assertThat(registry.cancel("RUN1")).isTrue();
    }
}
