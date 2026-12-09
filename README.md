# Distributed Rate Limiter

**A Spring Boot rate-limiting service with five swappable algorithms, weighted request costs, and PostgreSQL row locks so several app instances share one correct quota.**

![Java 17](https://img.shields.io/badge/Java-17-orange) ![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F) ![PostgreSQL](https://img.shields.io/badge/PostgreSQL-17-blue) ![Docker Compose](https://img.shields.io/badge/Docker-Compose-2496ED)

A trusted internal caller asks `POST /api/check` whether a client may perform an operation. The service answers `200` (allowed) or `429` (with a retry estimate), and the answer stays correct when many instances run against one database.

## Highlights

- **Five algorithms, one API:** token bucket, leaky bucket, fixed window, sliding window log and sliding window counter, chosen in configuration.
- **Weighted costs:** `STANDARD` spends 1 unit and `EXPENSIVE` spends 3, all or nothing.
- **Correct under concurrency:** every check locks the client's state row, reads database time, decides and saves in one transaction.
- **Clear failures:** validation errors return `400`; database failures return `503` and grant nothing.
- **18 unit tests** for strategy selection, weighted spending, refill, boundaries and retry calculations.

### Verification status

Checked on 2026-12-09 against the code on `main`:

| Check | Result |
|---|---|
| `mvn test` | 18 tests, 0 failures |
| Four `EXPENSIVE` checks in a row (token bucket) | 200, 200, 200, then 429 with `retryAfterSeconds: 2` |
| 40 concurrent `STANDARD` checks for one client, split across two app instances on one database | exactly 10 allowed, 30 rejected |

The two-instance run started the jar twice against PostgreSQL 17 rather than through `docker compose`. There is no CI workflow and no automated database concurrency test in the repository yet; the concurrency result above was a manual run.

## Choose an algorithm

Edit `src/main/resources/application.properties`:

```properties
rate-limiter.algorithm=TOKEN_BUCKET
```

| Setting | Behavior |
|---|---|
| `TOKEN_BUCKET` | Capacity of 10; refill 1 token per second |
| `LEAKY_BUCKET` | Occupied capacity of 10; drain 1 unit per second; immediate admission decisions without a request queue |
| `FIXED_WINDOW` | 10 cost units per aligned 10-second window |
| `SLIDING_WINDOW_LOG` | At most 10 cost units in the last 10 seconds, tracked by accepted events |
| `SLIDING_WINDOW_COUNTER` | Approximate rolling usage from the current and previous 10-second windows |

Restart the application after changing the algorithm. For Docker, rebuild with the command below. The algorithm is selected once at startup, and an invalid value fails startup.

## Run with Docker

Start Docker Engine with Compose, then run:

```shell
git clone https://github.com/KVLMadhav/distributed-rate-limiter.git
cd distributed-rate-limiter
docker compose up --build -d
docker compose ps
docker compose logs --tail=30 app
```

Compose starts one Java application on port 8080 and one PostgreSQL database. Maven builds Java inside Docker, so a separate local Maven or Java installation is not required for this flow. The first build needs internet access to download dependencies and images.

## Call the backend API

Send `POST http://localhost:8080/api/check` with this JSON body:

```json
{"clientId":"demo_1","operation":"EXPENSIVE"}
```

In PowerShell 7:

```powershell
$body = @{ clientId = 'demo_1'; operation = 'EXPENSIVE' } | ConvertTo-Json -Compress
$response = Invoke-WebRequest -SkipHttpErrorCheck -Uri 'http://localhost:8080/api/check' -Method Post -ContentType 'application/json' -Body $body
$response.StatusCode
$response.Content
```

For a fresh client with token bucket, expect HTTP 200:

```json
{"allowed":true,"clientId":"demo_1","operation":"EXPENSIVE","cost":3,"remainingTokens":7.000000,"retryAfterSeconds":0,"algorithm":"TOKEN_BUCKET"}
```

Three expensive checks in a rapid burst usually leave about 1 unit. A fourth returns 429 unless enough time has passed for refill. `remainingTokens` means remaining cost units for the window algorithms; it is an estimate for sliding window counter. Retry times assume no other requests spend allowance meanwhile.

There is no frontend or web preview. The endpoint grants a permit; the caller is responsible for performing protected work only after an allowed decision.

## Tests

With local Java 17 and Maven installed:

```shell
mvn test
mvn package
```

The tests run without PostgreSQL. They check calculations and configuration selection; they do not replace a database concurrency test or a production load test.

## Database state

`src/main/resources/schema.sql` creates the current tables at application startup:

- `rate_limit_state`: state and a lock target for each `(client_id, algorithm)` pair.
- `rate_limit_event`: accepted sliding-window-log events, indexed by client and time.

Every check locks its state row, reads database time, evaluates the configured algorithm, and saves within one transaction. Clients checking different rows can proceed independently. To inspect the data:

```shell
docker compose exec -T db psql -U limiter -d limiter -c "SELECT * FROM rate_limit_state;"
```

Stop containers while retaining the database volume:

```shell
docker compose down
```

## Scope and limitations

This project trusts an internal caller to supply the client ID and correct operation type; it does not implement authentication. All application instances serving one shared quota must use the same algorithm. State is separate per algorithm, so switching algorithms is not a migration of an existing quota. Repeated successful checks spend allowance again; idempotent retries are not implemented.

Leaky bucket here is admission policing and produces equivalent decisions to token bucket with the configured parameters; it does not smooth execution through a queue. Sliding window counter approximates rolling usage. Sliding window log expires events when that client checks again, so inactive rows need a separate cleanup policy at larger scale. Database failures return 503, and a hot client's row can become a bottleneck. The Compose credentials are development-only examples.

## Learning material

- [Current algorithm design and implementation](ALGORITHMS.md)
- [Run and GitHub commands for the local D: workspace](RUN_AND_GITHUB.md)
- [Original system-design learning guide](GUIDE.md) — describes the earlier token-bucket version; use the current source and algorithm guide for the five-algorithm implementation.

`db/init/001_schema.sql` is the historical schema from the original guide; the current runtime uses `src/main/resources/schema.sql`.
