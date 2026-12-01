package io.github.mojtaba98mz.scheduler;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Accrues the daily vault storage fee for every gold holding.
 *
 * <p>Correct on its own, without any lock:
 * <ul>
 *   <li>{@code job_runs} records which business days are done, so a day is never redone once completed;</li>
 *   <li>the primary key on {@code (account_id, business_date)} makes every row insert idempotent, so an
 *       interrupted run can simply be started again and only writes what is missing;</li>
 *   <li>each batch commits on its own, so a crash loses at most one batch of progress.</li>
 * </ul>
 * The ShedLock lock in {@link StorageFeeAccrualJob} only keeps instances from doing this work in parallel.
 */
@Service
public class StorageFeeAccrualService {

    public static final String JOB_NAME = "storage-fee-accrual";

    private static final Logger log = LoggerFactory.getLogger(StorageFeeAccrualService.class);

    private final JdbcClient jdbc;
    private final BigDecimal dailyRate;
    private final int batchSize;

    public StorageFeeAccrualService(JdbcClient jdbc,
                                    @Value("${scheduler.accrual.annual-rate}") BigDecimal annualRate,
                                    @Value("${scheduler.accrual.batch-size}") int batchSize) {
        this.jdbc = jdbc;
        this.dailyRate = annualRate.divide(BigDecimal.valueOf(365), MathContext.DECIMAL64);
        this.batchSize = batchSize;
    }

    /**
     * Runs every business day in the look-back window that is not completed yet, oldest first.
     * After downtime, the next run fills in the days that were missed.
     */
    public List<AccrualOutcome> catchUp(LocalDate today, int lookbackDays) {
        List<AccrualOutcome> outcomes = new ArrayList<>();
        for (int daysAgo = lookbackDays; daysAgo >= 1; daysAgo--) {
            outcomes.add(runFor(today.minusDays(daysAgo)));
        }
        return outcomes;
    }

    public AccrualOutcome runFor(LocalDate businessDate) {
        if (!claim(businessDate)) {
            return AccrualOutcome.alreadyCompleted(businessDate);
        }

        int accrued = 0;
        String after = "";
        while (true) {
            List<String> page = jdbc.sql("""
                            SELECT account_id FROM holdings
                             WHERE account_id > :after
                             ORDER BY account_id
                             LIMIT :size
                            """)
                    .param("after", after)
                    .param("size", batchSize)
                    .query(String.class)
                    .list();
            if (page.isEmpty()) {
                break;
            }
            String until = page.get(page.size() - 1);
            accrued += accrueRange(businessDate, after, until);
            after = until;
        }

        jdbc.sql("""
                        UPDATE job_runs
                           SET status = 'COMPLETED', finished_at = now(), processed = processed + :accrued
                         WHERE job_name = :job AND business_date = :date
                        """)
                .param("accrued", accrued)
                .param("job", JOB_NAME)
                .param("date", businessDate)
                .update();
        log.info("Storage fees for {} completed: {} accounts accrued", businessDate, accrued);
        return AccrualOutcome.completed(businessDate, accrued);
    }

    /**
     * Marks the day RUNNING unless it is already COMPLETED. A RUNNING row left behind by a crashed instance is
     * taken over, which is safe because the accrual inserts are idempotent.
     */
    private boolean claim(LocalDate businessDate) {
        return jdbc.sql("""
                        INSERT INTO job_runs (job_name, business_date, status, started_at, processed)
                        VALUES (:job, :date, 'RUNNING', now(), 0)
                        ON CONFLICT (job_name, business_date) DO UPDATE
                           SET status = 'RUNNING', started_at = now()
                         WHERE job_runs.status <> 'COMPLETED'
                        RETURNING business_date
                        """)
                .param("job", JOB_NAME)
                .param("date", businessDate)
                .query((rs, rowNum) -> rs.getDate("business_date"))
                .optional()
                .isPresent();
    }

    private int accrueRange(LocalDate businessDate, String after, String until) {
        return jdbc.sql("""
                        INSERT INTO storage_fee_accruals (account_id, business_date, grams, fee_grams, created_at)
                        SELECT account_id, CAST(:date AS date), grams, round(grams * CAST(:rate AS numeric), 8), now()
                          FROM holdings
                         WHERE account_id > :after AND account_id <= :until
                        ON CONFLICT (account_id, business_date) DO NOTHING
                        """)
                .param("date", businessDate)
                .param("rate", dailyRate)
                .param("after", after)
                .param("until", until)
                .update();
    }
}
