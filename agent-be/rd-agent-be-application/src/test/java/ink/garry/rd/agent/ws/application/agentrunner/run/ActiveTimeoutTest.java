package ink.garry.rd.agent.ws.application.agentrunner.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import ink.garry.rd.agent.ws.client.agentrunner.UserInputRequiredEvent;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * 活跃超时：有输出就不算超时，HITL 等待期间不计时。
 */
class ActiveTimeoutTest {

    @Test
    void raisesTimeoutWhenSilentTooLong() {
        assertThatThrownBy(() -> ActiveTimeout.apply(Flux.never(), Duration.ofSeconds(1)).blockLast())
                .hasCauseInstanceOf(TimeoutException.class);
    }

    @Test
    void keepsAliveWhileFramesKeepComing() {
        Flux<AgentInvokeFrame> frames = Flux.interval(Duration.ofMillis(300))
                .take(6)
                .map(i -> AgentInvokeFrame.agent(null));
        assertThat(ActiveTimeout.apply(frames, Duration.ofSeconds(1)).count().block()).isEqualTo(6L);
    }

    @Test
    void hitlWaitDoesNotCountAsIdle() {
        Flux<AgentInvokeFrame> frames = Flux.concat(
                Flux.just(AgentInvokeFrame.userInputRequired(new UserInputRequiredEvent())),
                Mono.delay(Duration.ofSeconds(3)).map(ignored -> AgentInvokeFrame.agent(null)));
        assertThat(ActiveTimeout.apply(frames, Duration.ofSeconds(1)).count().block()).isEqualTo(2L);
    }

    @Test
    void idleCanBeDisabledWhileMaxDurationStillGuards() {
        assertThatThrownBy(() -> ActiveTimeout.apply(
                Flux.never(), Duration.ZERO, Duration.ofMillis(200)).blockLast())
                .hasCauseInstanceOf(TimeoutException.class);
    }

    @Test
    void activityFramesKeepRunAlive() {
        Flux<AgentInvokeFrame> frames = Flux.interval(Duration.ofMillis(300))
                .take(6)
                .map(i -> AgentInvokeFrame.activity());
        assertThat(ActiveTimeout.apply(frames, Duration.ofSeconds(1), Duration.ofMinutes(1))
                .count().block()).isEqualTo(6L);
    }
}
