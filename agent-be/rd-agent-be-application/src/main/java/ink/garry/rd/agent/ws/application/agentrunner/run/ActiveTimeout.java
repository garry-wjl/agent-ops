package ink.garry.rd.agent.ws.application.agentrunner.run;

import ink.garry.rd.agent.ws.application.agentrunner.AgentInvokeFrame;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 活跃超时：以"多久没有新帧"计时，等待用户填表（HITL）期间不计入。
 * <p>
 * 取代整轮总时长硬超时：长任务只要还在产出就不会被误杀，HITL 也能等到既定时限；
 * 只有真正卡死（长时间无任何输出且不处于 HITL）才终止。
 */
public final class ActiveTimeout {

    private static final Duration TICK = Duration.ofSeconds(1);

    private final AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong hitlStartedAt = new AtomicLong(0);
    private final AtomicLong hitlAccumulated = new AtomicLong(0);

    private ActiveTimeout() {
    }

    /**
     * 套用活跃超时（无最大时长兜底）。
     *
     * @param source 原始帧流
     * @param idle   允许的最长无输出时长（HITL 期间不计）；0 或负数表示关闭
     * @return 带超时的帧流
     */
    public static Flux<AgentInvokeFrame> apply(Flux<AgentInvokeFrame> source, Duration idle) {
        return apply(source, idle, Duration.ZERO);
    }

    /**
     * 套用活跃超时 + 最大时长兜底。
     *
     * @param source      原始帧流
     * @param idle        允许的最长无输出时长（HITL 期间不计）；0 或负数表示关闭
     * @param maxDuration 单轮绝对上限；0 或负数表示不限制
     * @return 带超时的帧流
     */
    public static Flux<AgentInvokeFrame> apply(Flux<AgentInvokeFrame> source,
                                               Duration idle,
                                               Duration maxDuration) {
        ActiveTimeout clock = new ActiveTimeout();
        Flux<AgentInvokeFrame> guarded = source
                .doOnNext(frame -> clock.onFrame(frame))
                .doOnSubscribe(sub -> clock.lastActivity.set(System.currentTimeMillis()));

        Flux<Long> expired = null;
        if (idle != null && idle.toMillis() > 0) {
            expired = Flux.interval(TICK, Schedulers.parallel())
                    .filter(tick -> clock.idleMillis() > idle.toMillis())
                    .next()
                    .flatMapMany(tick -> Flux.<Long>error(new TimeoutException(
                            "运行超时：" + idle.toSeconds() + "s 内无输出")));
        }
        if (maxDuration != null && maxDuration.toMillis() > 0) {
            Flux<Long> maxExpired = Mono.delay(maxDuration)
                    .flatMapMany(ignored -> Flux.<Long>error(new TimeoutException(
                            "运行超过最大时长：" + maxDuration.toSeconds() + "s")));
            expired = expired == null ? maxExpired : Flux.merge(expired, maxExpired);
        }
        return expired == null ? guarded : guarded.takeUntilOther(expired);
    }

    private void onFrame(AgentInvokeFrame frame) {
        long now = System.currentTimeMillis();
        if (frame != null && frame.isUserInputRequired()) {
            hitlStartedAt.compareAndSet(0, now);
            lastActivity.set(now);
            return;
        }
        if (hitlStartedAt.get() != 0) {
            long started = hitlStartedAt.getAndSet(0);
            hitlAccumulated.addAndGet(Math.max(0, now - started));
        }
        lastActivity.set(now);
    }

    private long idleMillis() {
        long now = System.currentTimeMillis();
        long started = hitlStartedAt.get();
        if (started != 0) {
            // HITL 进行中：等待时间不计入空闲
            return 0;
        }
        return now - lastActivity.get() - hitlAccumulated.get();
    }
}
