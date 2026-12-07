package ink.garry.rd.agent.ws.application.agentrunner.run;

import static org.assertj.core.api.Assertions.assertThat;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class AgentRunFrameWriterTest {

    @Test
    void completeMarksDoneOnce() throws Exception {
        AtomicInteger appends = new AtomicInteger();
        AtomicReference<AgentRunStatus> status = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        AgentRunFrameWriter.subscribe(
                Flux.just(AgentInvokeFrame.agent(null)),
                Schedulers.parallel(),
                Schedulers.immediate(),
                frame -> appends.incrementAndGet(),
                next -> {
                    status.set(next);
                    done.countDown();
                },
                err -> {
                    throw new AssertionError(err);
                });
        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(appends).hasValue(1);
        assertThat(status).hasValue(AgentRunStatus.DONE);
    }

    @Test
    void cancelMarksFailed() {
        AtomicReference<AgentRunStatus> status = new AtomicReference<>();
        var subscription = AgentRunFrameWriter.subscribe(
                Flux.never(),
                Schedulers.parallel(),
                Schedulers.immediate(),
                frame -> {
                },
                status::set,
                err -> {
                });
        subscription.dispose();
        assertThat(status).hasValue(AgentRunStatus.FAILED);
    }

    @Test
    void activeTimeoutMarksFailedOnce() throws Exception {
        AtomicInteger finishes = new AtomicInteger();
        AtomicReference<AgentRunStatus> status = new AtomicReference<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        AgentRunFrameWriter.subscribe(
                ActiveTimeout.apply(Flux.never(), Duration.ofSeconds(1)),
                Schedulers.parallel(),
                Schedulers.immediate(),
                frame -> {
                    throw new AssertionError("no frame");
                },
                next -> {
                    finishes.incrementAndGet();
                    status.set(next);
                    done.countDown();
                },
                error::set);
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(finishes).hasValue(1);
        assertThat(status).hasValue(AgentRunStatus.FAILED);
        assertThat(error.get()).isInstanceOf(TimeoutException.class);
    }
}
