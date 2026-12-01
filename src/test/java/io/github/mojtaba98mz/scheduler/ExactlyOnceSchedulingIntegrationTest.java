package io.github.mojtaba98mz.scheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

@SpringBootTest(properties = {
        "scheduler.accrual.batch-size=100",
        "scheduler.accrual.lookback-days=3",
        "scheduler.accrual.lock-at-least-for=PT1M"
})
class ExactlyOnceSchedulingIntegrationTest {

    private static final int ACCOUNTS = 1_000;
    private static final LocalDate DAY = LocalDate.of(2026, 3, 9);

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private StorageFeeAccrualJob job;

    @Autowired
    private StorageFeeAccrualService accruals;

    @Autowired
    private JdbcClient jdbc;

    @BeforeEach
    void seedHoldings() {
        jdbc.sql("TRUNCATE storage_fee_accruals, job_runs, holdings, shedlock").update();
        jdbc.sql("""
                        INSERT INTO holdings (account_id, grams)
                        SELECT 'acc-' || lpad(g::text, 5, '0'), 10 FROM generate_series(1, :n) g
                        """)
                .param("n", ACCOUNTS)
                .update();
    }

    @Test
    void onlyOneOfManyInstancesRunsTheScheduledJob() throws Exception {
        int before = job.executions();

        // Eight "instances" fire at the same moment; every call goes through the ShedLock proxy.
        Concurrently.run(8, () -> {
            job.run();
            return null;
        });

        assertThat(job.executions() - before).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM job_runs WHERE status = 'COMPLETED'")).isEqualTo(3);
        assertThat(count("SELECT count(*) FROM storage_fee_accruals")).isEqualTo(3 * ACCOUNTS);
    }

    @Test
    void aCompletedDayIsNeverAccruedAgain() {
        AccrualOutcome first = accruals.runFor(DAY);
        AccrualOutcome second = accruals.runFor(DAY);

        assertThat(first.status()).isEqualTo(AccrualOutcome.Status.COMPLETED);
        assertThat(first.accrued()).isEqualTo(ACCOUNTS);
        assertThat(second.status()).isEqualTo(AccrualOutcome.Status.ALREADY_COMPLETED);
        assertThat(accruedOn(DAY)).isEqualTo(ACCOUNTS);
    }

    @Test
    void anInterruptedRunIsResumedWithoutChargingAnyoneTwice() {
        // Simulate an instance that crashed after writing the first three batches.
        jdbc.sql("INSERT INTO job_runs (job_name, business_date, status, started_at) VALUES (:job, :date, 'RUNNING', now())")
                .param("job", StorageFeeAccrualService.JOB_NAME)
                .param("date", DAY)
                .update();
        jdbc.sql("""
                        INSERT INTO storage_fee_accruals (account_id, business_date, grams, fee_grams, created_at)
                        SELECT account_id, CAST(:date AS date), grams, 0.00003288, now()
                          FROM holdings ORDER BY account_id LIMIT 300
                        """)
                .param("date", DAY)
                .update();

        AccrualOutcome resumed = accruals.runFor(DAY);

        assertThat(resumed.status()).isEqualTo(AccrualOutcome.Status.COMPLETED);
        assertThat(resumed.accrued()).isEqualTo(ACCOUNTS - 300);
        assertThat(accruedOn(DAY)).isEqualTo(ACCOUNTS);
    }

    @Test
    void daysMissedDuringDowntimeAreCaughtUpOldestFirst() {
        accruals.runFor(LocalDate.of(2026, 3, 6));

        // The service was down from the 7th; it comes back on the 10th with a 4-day look-back.
        List<AccrualOutcome> outcomes = accruals.catchUp(LocalDate.of(2026, 3, 10), 4);

        assertThat(outcomes).extracting(AccrualOutcome::businessDate).containsExactly(
                LocalDate.of(2026, 3, 6), LocalDate.of(2026, 3, 7), LocalDate.of(2026, 3, 8), LocalDate.of(2026, 3, 9));
        assertThat(outcomes).extracting(AccrualOutcome::status).containsExactly(
                AccrualOutcome.Status.ALREADY_COMPLETED, AccrualOutcome.Status.COMPLETED,
                AccrualOutcome.Status.COMPLETED, AccrualOutcome.Status.COMPLETED);
        assertThat(count("SELECT count(*) FROM storage_fee_accruals")).isEqualTo(4 * ACCOUNTS);
    }

    @Test
    void evenWithoutTheLockConcurrentRunsChargeEachAccountOnce() throws Exception {
        // Bypass ShedLock entirely: four workers run the same day in parallel.
        List<AccrualOutcome> outcomes = Concurrently.run(4, () -> accruals.runFor(DAY));

        assertThat(outcomes.stream().mapToInt(AccrualOutcome::accrued).sum()).isEqualTo(ACCOUNTS);
        assertThat(accruedOn(DAY)).isEqualTo(ACCOUNTS);
    }

    @Test
    void feeIsTheDailyShareOfTheAnnualRate() {
        accruals.runFor(DAY);

        BigDecimal fee = jdbc.sql("SELECT fee_grams FROM storage_fee_accruals WHERE account_id = 'acc-00001'")
                .query(BigDecimal.class)
                .single();
        // 10 g x 0.12% / 365, rounded to 8 decimals
        assertThat(fee).isEqualByComparingTo("0.00003288");
    }

    private int accruedOn(LocalDate date) {
        return jdbc.sql("SELECT count(*) FROM storage_fee_accruals WHERE business_date = :date")
                .param("date", date)
                .query(Integer.class)
                .single();
    }

    private int count(String sql) {
        return jdbc.sql(sql).query(Integer.class).single();
    }
}
