# exactly-once-scheduler

[![CI](https://github.com/Mojtaba98mz/exactly-once-scheduler/actions/workflows/ci.yml/badge.svg)](https://github.com/Mojtaba98mz/exactly-once-scheduler/actions/workflows/ci.yml)

Scheduled jobs on a horizontally scaled service: **never run twice, never silently missed.**

Java 21 · Spring Boot 3.5 · ShedLock · PostgreSQL · Flyway · Testcontainers

> In production I rebuilt the job schedulers of a multi-instance trading service after duplicate and missed
> executions that persisted until the next release (there with JobRunr and distributed locks). This repo shows the
> same ideas with ShedLock, applied to a daily vault storage fee on customers' gold holdings.

## The problem

Every instance of a Spring Boot service runs its own `@Scheduled` methods. Scale to three pods and a daily job
runs three times. Add a lock, and new problems appear:

- the pod holding the lock dies mid-run — is the day half done, or done?
- all pods are down at 00:30 during a deploy — the day is simply skipped;
- the lock lease expires while the job is still running — now two pods run it after all.

## Three layers

| Layer | Mechanism | Guarantees |
|---|---|---|
| Contention | **ShedLock** on a database table, `usingDbTime()` | Normally only one pod does the work |
| Per-day state | **`job_runs`** row per (job, business date): `RUNNING` → `COMPLETED` | A completed day is never redone; missed days are found and caught up |
| Per-item idempotency | **Primary key** `(account_id, business_date)` + `ON CONFLICT DO NOTHING`, committed per batch | A crashed or concurrent run can be restarted and only writes what is missing |

The lock is the optimisation. The two layers below it are the guarantees — the test
`evenWithoutTheLockConcurrentRunsChargeEachAccountOnce` removes the lock and still charges every account exactly once.

```mermaid
flowchart TD
    A["@Scheduled 00:30 on every pod"] --> L{ShedLock acquired?}
    L -- no --> S[skip]
    L -- yes --> C["catch up: for each day in look-back window"]
    C --> R{"job_runs(day) COMPLETED?"}
    R -- yes --> N[next day]
    R -- "no / crashed RUNNING" --> B["accrue in batches of 500<br/>INSERT ... ON CONFLICT DO NOTHING"]
    B --> D["mark COMPLETED"] --> N
```

## Design decisions

**Locks in the database, using database time.** The lock lives next to the data it protects — no extra
infrastructure, and lock and data fail together. Comparing leases against the database clock means clock skew
between pods cannot make a lock look expired early.

**`lockAtMostFor` and `lockAtLeastFor` both matter.** At-most frees the lock if the holder dies, so it must exceed
the longest run. At-least keeps the lock for a minimum time, so pods whose schedulers fire a few seconds apart don't
each run a short job in turn.

**Business date, not wall-clock time.** The job is about *a day's fee*, not *the moment it ran*. Recording
completion per business date is what makes "was yesterday done?" answerable after a crash or an outage.

**Keyset batches, committed separately.** Progress survives a crash; the database never holds one huge transaction;
the restart cost is at most one batch.

## Tests

| Test | Proves |
|---|---|
| `onlyOneOfManyInstancesRunsTheScheduledJob` | 8 simultaneous triggers through the ShedLock proxy → one execution |
| `aCompletedDayIsNeverAccruedAgain` | Re-running a completed day is a no-op |
| `anInterruptedRunIsResumedWithoutChargingAnyoneTwice` | A crashed run (300 of 1,000 done) resumes and writes exactly the missing 700 |
| `daysMissedDuringDowntimeAreCaughtUpOldestFirst` | Three missed days are filled in, in order, after the service returns |
| `evenWithoutTheLockConcurrentRunsChargeEachAccountOnce` | Four parallel runs without any lock still charge each account once |

## Running it

```bash
mvn verify                    # Docker required
docker compose up -d && mvn spring-boot:run
```

## Simplifications

- The fee uses current holdings rather than an end-of-day snapshot; a real system would accrue on the
  balance as of the business date.
- One job; with many jobs, the `job_runs` pattern generalises unchanged.

---

**Mojtaba Zamandi** — Senior Java Backend Engineer · [LinkedIn](https://www.linkedin.com/in/mojtaba-zamandi)
