package io.github.mojtaba98mz.scheduler;

import java.time.LocalDate;

/**
 * @param accrued number of accounts accrued by this call (excludes rows an earlier, interrupted run already wrote)
 */
public record AccrualOutcome(LocalDate businessDate, Status status, int accrued) {

    public enum Status {
        COMPLETED,
        ALREADY_COMPLETED
    }

    static AccrualOutcome completed(LocalDate date, int accrued) {
        return new AccrualOutcome(date, Status.COMPLETED, accrued);
    }

    static AccrualOutcome alreadyCompleted(LocalDate date) {
        return new AccrualOutcome(date, Status.ALREADY_COMPLETED, 0);
    }
}
