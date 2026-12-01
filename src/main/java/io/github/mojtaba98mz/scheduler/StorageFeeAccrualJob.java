package io.github.mojtaba98mz.scheduler;

import java.time.Clock;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import net.javacrumbs.shedlock.core.LockAssert;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Every instance of the service schedules this job; ShedLock lets only one of them run it.
 *
 * <ul>
 *   <li>{@code lockAtMostFor} - if the holder dies, the lock frees itself after this long. Must be longer than
 *       the job ever takes, or a second instance starts while the first is still working.</li>
 *   <li>{@code lockAtLeastFor} - keeps the lock for a minimum time even if the job is fast, so instances whose
 *       clocks fire a few seconds apart do not each run it in turn.</li>
 * </ul>
 */
@Component
public class StorageFeeAccrualJob {

    private final StorageFeeAccrualService accruals;
    private final Clock clock;
    private final int lookbackDays;
    private final AtomicInteger executions = new AtomicInteger();

    public StorageFeeAccrualJob(StorageFeeAccrualService accruals, Clock clock,
                                @Value("${scheduler.accrual.lookback-days}") int lookbackDays) {
        this.accruals = accruals;
        this.clock = clock;
        this.lookbackDays = lookbackDays;
    }

    @Scheduled(cron = "${scheduler.accrual.cron}", zone = "${scheduler.zone}")
    @SchedulerLock(name = StorageFeeAccrualService.JOB_NAME,
            lockAtMostFor = "${scheduler.accrual.lock-at-most-for}",
            lockAtLeastFor = "${scheduler.accrual.lock-at-least-for}")
    public void run() {
        LockAssert.assertLocked();
        executions.incrementAndGet();
        accruals.catchUp(LocalDate.now(clock), lookbackDays);
    }

    /** How many times this instance actually executed the job body (as opposed to being skipped by the lock). */
    public int executions() {
        return executions.get();
    }
}
