# Choose the algorithm in configuration

Edit `src/main/resources/application.properties`:

```properties
rate-limiter.algorithm=SLIDING_WINDOW_LOG
```

Choose exactly one of these five values. You do not change the controller or service when switching.

| Value | Rule | Main trade-off |
|---|---|---|
| `TOKEN_BUCKET` | Start with 10 tokens; refill 1 token/second, capped at 10 | Allows a burst and then steady traffic |
| `LEAKY_BUCKET` | Add accepted cost to occupied capacity (max 10); drain 1 unit/second | This is admission policing, not a queue that spaces out execution; with these parameters its decisions are equivalent to token bucket |
| `FIXED_WINDOW` | Spend at most 10 units per aligned 10-second window | Can allow 10 just before a boundary and another 10 just after |
| `SLIDING_WINDOW_LOG` | Spend at most 10 units in the last 10 seconds | Exact at millisecond precision, but stores each accepted check |
| `SLIDING_WINDOW_COUNTER` | Current window count plus a decaying fraction of the previous count | Constant-sized state, but an approximate rolling limit; may over- or under-allow compared with the exact log |

Every algorithm charges `STANDARD=1` and `EXPENSIVE=3`, all or nothing. The constants (10 units, 10 seconds, 1 unit/second) intentionally stay fixed so this change teaches strategy selection. `remainingTokens` is retained for compatibility: for window algorithms it means remaining cost units, and for sliding counter it is an estimate. `retryAfterSeconds` assumes no intervening requests.

If you prefer YAML, replace the algorithm property with this in `application.yaml` and keep the datasource/server/SQL-init settings in properties. Do not define the algorithm in both files.

```yaml
rate-limiter:
  algorithm: SLIDING_WINDOW_LOG
```

Spring Boot binds the setting to `AlgorithmType` through `@ConfigurationProperties`. `LimiterConfiguration` creates exactly one `RateLimitAlgorithm` implementation. An invalid name fails startup with a binding error. Changes take effect after restart, not while the app is running. See [Spring Boot external configuration](https://docs.spring.io/spring-boot/reference/features/external-config.html).

## Build and run

From this project directory, with Docker Engine running:

```powershell
docker compose up --build -d
docker compose logs --tail=30 app
```

After changing `application.properties`, run the build command again. It rebuilds the JAR containing your setting and recreates the app. No database reset is needed.

```powershell
$body = @{ clientId = 'example_1'; operation = 'EXPENSIVE' } | ConvertTo-Json -Compress
1..4 | ForEach-Object {
    $r = Invoke-WebRequest -SkipHttpErrorCheck -Method Post `
        -Uri 'http://localhost:8080/api/check' -ContentType 'application/json' -Body $body
    "$($r.StatusCode) $($r.Content)"
}
```

For a fresh client and `SLIDING_WINDOW_LOG`, the first three calls return 200, leaving 7, 4, and 1 units; the fourth returns 429 if all calls complete within 10 seconds. Every response identifies the algorithm:

```json
{"allowed":true,"clientId":"example_1","operation":"EXPENSIVE","cost":3,"remainingTokens":7,"retryAfterSeconds":0,"algorithm":"SLIDING_WINDOW_LOG"}
```

Wait until the accepted calls are more than 10 seconds old and retry. It will allow again. For fixed window the quota resets at the aligned boundary, which may happen during the loop. For counter the decay is approximate; token and leaky buckets recover gradually. Use fresh client IDs when comparing algorithms.

Inspect state:

```powershell
docker compose exec -T db psql -U limiter -d limiter -c "SELECT * FROM rate_limit_state ORDER BY client_id, algorithm;"
docker compose exec -T db psql -U limiter -d limiter -c "SELECT * FROM rate_limit_event ORDER BY occurred_at, id;"
```

With local Maven and Java 17, run `mvn test` to verify selection, invalid configuration, refill, weighted denial, window boundaries, and retry calculation without needing PostgreSQL. For two instances, point both to the same database and use the same algorithm configuration. The provided Compose currently runs one app on port 8080.

## How the code fits together

```mermaid
flowchart LR
    P[application.properties algorithm] --> C[LimiterConfiguration]
    C --> A[One of five RateLimitAlgorithm implementations]
    R[POST /api/check] --> S[RateLimiterService transaction]
    S --> D[RateLimitRepository: lock client + algorithm]
    S --> A
    D --> DB[(PostgreSQL state and optional event log)]
```

`AlgorithmType` defines the five allowed names. `LimiterConfiguration` binds your property and selects one strategy; without it, changing text would not change the algorithm. `RateLimitAlgorithm` defines input state, events, and a common decision. The five `*Algorithm` files each own their algorithm's arithmetic and can be tested without HTTP or a database.

`RateLimiterService.check` owns one transaction for all five algorithms. `RateLimitRepository` inserts missing state, takes `SELECT ... FOR UPDATE`, and reads database time after acquiring the lock. It prunes and reads log entries only for sliding window log, and appends an event only when allowed. The row lock also protects the log: all callers for that client must lock the same state row before reading or appending events. State updates and event inserts commit together. PostgreSQL explains the lock behavior in its [row-lock documentation](https://www.postgresql.org/docs/17/explicit-locking.html).

`schema.sql` creates the shared state table with a composite primary key `(client_id, algorithm)`. Bucket modes use integer millionths of a token in `balance`; counter modes use `current_count`, `previous_count`, and `window_start`. Sliding log uses the indexed `rate_limit_event` table and its foreign key to state. `updated_at` stores epoch milliseconds; the service clamps time against it to avoid moving a client's clock backward.

`CheckController`, `CheckRequest`, `Operation`, and `ApiErrors` keep their original roles. `CheckResponse` adds `algorithm` so you can see which configuration was applied. The tests in `AlgorithmTest` check observable quota behavior; `ConfigurationTest` checks property selection and startup validation.

## Existing data and switching algorithms

The new schema is created at application startup using `spring.sql.init.mode=always`, including on existing Docker volumes. The old `rate_bucket` table is left intact and is no longer used. Its balance is not migrated: the first request under this implementation starts with fresh state. `db/init/001_schema.sql` is the historical token-bucket schema; Compose no longer mounts it. The authoritative current schema is `src/main/resources/schema.sql`.

Each algorithm has separate state. Switching to an algorithm for the first time gives a fresh allowance; switching back reuses its earlier state with normal time expiry/refill. This is explicit learning behavior, not a production quota migration. Restart all instances together: instances configured with different algorithms would enforce independent quotas. Do not use live algorithm switching to preserve a single strict quota across a rolling deployment without first designing a coordinated migration.

The log removes expired events when that client next checks. Inactive client rows and their final log entries remain until an explicit cleanup job is added. All algorithms still depend on PostgreSQL availability and can serialize on a hot client's row. No request queue, authentication, runtime refresh, or idempotent retries are added.

For the original mentoring walkthrough, see `GUIDE.md`; it describes the earlier single-algorithm design. This file and the current source describe the configurable implementation.
