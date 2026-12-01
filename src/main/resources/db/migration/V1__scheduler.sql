-- Gold held in the vault per customer account
CREATE TABLE holdings
(
    account_id VARCHAR(64) PRIMARY KEY,
    grams      NUMERIC(20, 4) NOT NULL CHECK (grams >= 0)
);

-- One fee per account per business day. The primary key is what makes re-running a day harmless.
CREATE TABLE storage_fee_accruals
(
    account_id    VARCHAR(64)    NOT NULL,
    business_date DATE           NOT NULL,
    grams         NUMERIC(20, 4) NOT NULL,
    fee_grams     NUMERIC(20, 8) NOT NULL,
    created_at    TIMESTAMPTZ    NOT NULL,
    PRIMARY KEY (account_id, business_date)
);

-- One row per job per business day: the record of what has been done, independent of any lock.
CREATE TABLE job_runs
(
    job_name      VARCHAR(64) NOT NULL,
    business_date DATE        NOT NULL,
    status        VARCHAR(16) NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED')),
    started_at    TIMESTAMPTZ NOT NULL,
    finished_at   TIMESTAMPTZ,
    processed     INT         NOT NULL DEFAULT 0,
    PRIMARY KEY (job_name, business_date)
);

-- ShedLock's lock table (https://github.com/lukas-krecan/ShedLock#jdbctemplate)
CREATE TABLE shedlock
(
    name       VARCHAR(64)  NOT NULL PRIMARY KEY,
    lock_until TIMESTAMP    NOT NULL,
    locked_at  TIMESTAMP    NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);
