# Distributed Rate Limiter: system design and a small Java project

> This is the original token-bucket learning walkthrough. The implementation now supports five algorithms selected in configuration. See [ALGORITHMS.md](ALGORITHMS.md) for the current architecture, schema, source-file roles, and run commands. Listings and two-instance commands below describe the earlier version.

This guide uses a token bucket with **10 tokens of capacity and 1 token refilled per second**. A `STANDARD` request costs 1 token. An `EXPENSIVE` request costs 3 tokens. The two Java instances share one PostgreSQL database. All sizes and traffic rates below are learning assumptions, not measurements.

## Part 1 — Understand the title and set the scope

A rate limiter decides whether a caller may make another request right now. *Distributed* means the decision stays correct when several application instances receive requests for the same caller. For example, a public API might permit client `shop_17` to burst up to 10 normal requests, then regain one request's worth of credit each second. Without a shared decision, two servers could each think the client still has credit and grant too many requests.

The users are backend services or API gateways that call the limiter before performing work. The end user experiences an allowed operation or an HTTP 429 response. In this learning project, a trusted internal caller sends `POST /api/check`; the project demonstrates the permit decision and does not perform the protected business operation.

**End-to-end example.** A gateway identifies `shop_17` from its authenticated API key, classifies a report-generation call as `EXPENSIVE`, and asks the limiter. Instance A reads the shared bucket in PostgreSQL, refills it by elapsed time, and atomically spends 3 tokens if available. It returns 200 with `allowed: true`; the gateway then runs the report. Later, instance B may receive another check for the same client. It sees the updated balance, even though A has its own Java memory. If fewer than 3 tokens remain, B returns 429 and a wait estimate. The gateway does not run the report.

The main operations are: identify the client and operation, refill and check a bucket, consume the correct number of tokens, reject when insufficient, and report a retry estimate. The interesting backend problem is that concurrent checks must not spend the same tokens twice.

**A. Interview-scale design.** Discuss a gateway, many Java limiter instances, a shared authoritative store, trusted identity and operation classification, hot clients, database throughput, errors, metrics, and staged scaling. These are design topics; the broader gateway, authentication, metrics pipeline, and alternative stores are **future design options**, not code in this project.

**B. Working learning project.** Two Spring Boot containers expose the same `POST /api/check` on host ports 8080 and 8081. One PostgreSQL container stores each client's bucket. The project implements weighted costs, refill, a row lock, validation, and 200/429/400/503 responses. It has one endpoint and one table.

**Assumptions.** This is an internal API. Its caller already knows the authenticated client ID and operation type. Clients do not directly control `clientId` or `operation` in a production deployment; that boundary is outside the demo. Every client has the same policy: capacity 10 and refill rate 1 token/second. Costs are fixed in Java. Tokens are spent by a check, even if later business work fails. No historical request log or dynamic policy editor is required.

## Part 2 — Select exactly one title-specific feature

| Candidate | Fit and real use | Engineering lesson | Java + PostgreSQL effort | Decision |
|---|---|---|---|---|
| **Weighted request costs** | An expensive API call should use more of the same client's allowance | Atomic multi-token spending under concurrency | Small | **Selected** |
| Per-client custom plans | Useful for paid tiers | Policy versioning and administration | Moderate; adds policy APIs and tables | Rejected for this project |
| Temporary emergency exemptions | Useful during incidents | Expiring overrides and auditability | Moderate; adds a second decision path | Rejected for this project |

### The feature: weighted request costs

**Problem.** Counting a cheap status lookup and a costly report as equal lets a client run too many reports while staying under a request-count limit.

**Before and after.** With a plain count, `shop_17` can send 10 reports in a burst. With weighted costs and a full 10-token bucket, it can send three `EXPENSIVE` requests costing 3 each, leaving 1 token. The fourth expensive request is rejected. One `STANDARD` request could still be allowed if it arrives before another operation spends that token.

**Behavior.** `STANDARD` costs 1; `EXPENSIVE` costs 3. The service first refills tokens based on database time, up to 10, then either spends the entire cost or spends nothing. A rejected check still updates the refill timestamp and preserved balance. The response reports the cost, remaining tokens, and whole seconds until enough tokens should be available. That wait is an estimate: another request can spend tokens meanwhile.

**Edges.** Exactly 3 tokens permits one expensive operation. A balance of 2.999999 does not. Two simultaneous expensive checks against 3 tokens must result in one allow and one reject. A newly seen client starts full. Refill never exceeds 10. A malformed operation is a 400. A database failure yields 503 and grants no permit. Replaying a check may spend again; this API is intentionally not idempotent.

**Data and API.** The `rate_bucket` row stores `client_id`, fractional `tokens`, and `updated_at`. `POST /api/check` takes `clientId` and `operation`. It returns 200 or 429 with the same response shape. The operation enum holds the two costs; callers cannot submit arbitrary numeric costs.

**Request path.** `CheckController` validates the JSON and calls `RateLimiterService`. The service starts a transaction, asks `BucketRepository` to create a missing row, locks that row, gets PostgreSQL's current time *after* the lock, computes refill and cost, and saves the balance. The transaction commits before the controller returns its response.

**Failure prevention.** Without a row lock, two instances could both read 3 tokens and each spend 3. `SELECT ... FOR UPDATE` makes the second wait and then read the first one's committed balance. The primary key plus `INSERT ... ON CONFLICT DO NOTHING` handles concurrent first requests. The table's token bound catches a programming error that would save a negative or overfull balance. PostgreSQL time avoids disagreement between app clocks. If the database is unavailable, the service cannot know the shared balance, so it returns 503.

**Trade-offs.** PostgreSQL is durable and easy to reason about, but a hot client's row serializes checks, every check writes, and a 429 flood still reaches the database. The cost enum is simple but changing costs needs a deployment. The demo does not authenticate callers, deduplicate retried checks, or prove end-to-end enforcement with protected work.

**What you learn.** A rate limit is an atomic resource-spending rule, not just a counter. You learn to connect a business cost rule to transactions, row locks, response behavior, and failure policy.

**Honest resume line.** “Built a two-instance Java rate limiter backed by PostgreSQL, with weighted request costs and transactional row locking to prevent concurrent overspending.” In an interview, add that it is a learning implementation; do not claim production-scale throughput or gateway enforcement.

**Feature traceability checklist (design plan).**

| Requirement | Architecture | API | Database | Java | Demonstration | Interview |
|---|---|---|---|---|---|---|
| Expensive requests spend 3 tokens atomically | Both app instances use one shared store | `POST /api/check`, `operation: EXPENSIVE` | One locked `rate_bucket` row | `Operation`, `RateLimiterService`, `BucketRepository` | Send four expensive checks across 8080/8081 | Explain cost, locking, and 429 |

## Part 3 — Requirements and design goals

**Functional requirements, in priority order:**

1. Decide allow or reject for a client using one shared bucket across both instances.
2. Refill at 1 token/second, cap at 10, and spend only when enough tokens exist.
3. **Weighted costs:** spend 1 for `STANDARD` or 3 for `EXPENSIVE`, all or nothing.
4. Return 429 with remaining tokens and a retry estimate when rejected.
5. Validate the client ID and operation; return a clear 400 for invalid input.
6. Return 503 when the shared database cannot make a trustworthy decision.

| Non-functional goal | Why it matters | How to recognize it |
|---|---|---|
| Correctness | Extra permits defeat the limit | Two concurrent checks cannot spend the same tokens; schema rejects out-of-range balances |
| Low response time | A limiter sits before every protected operation | Measure p95/p99 check latency and row-lock wait; this small project sets no production SLO |
| Concurrency | Several instances see the same client | Alternating host ports still changes one database row |
| Reliability | Database trouble should not silently allow excess traffic | A failed database transaction yields 503; the caller decides how to handle it |
| Security | False client IDs or cheap operations would bypass policy | In production, an authenticated gateway derives both fields; the demo trusts its caller |
| Maintainability | The rule should be easy to inspect | Costs live in one enum; SQL is isolated in one repository |
| Growth | Per-check writes can overwhelm one database | Track database CPU, WAL, connection use, lock wait, and latency before scaling |

The central design challenge is **one correct permit decision across instances**. The feature adds **atomic spending of different token amounts**, especially when concurrent operations have different costs.

## Part 4 — Capacity estimation

Assume, for interview reasoning, 10,000 active clients averaging 2 checks/minute each. Average rate is `10,000 × 2 / 60 ≈ 333 checks/second`. A 5× busy period is about 1,667 checks/second. If the rate were steady all day, `333 × 86,400 ≈ 28.8 million checks/day`. Each check updates a bucket row, but it does **not** create a request-history row.

There are at most about 10,000 active bucket rows in this example. If a row plus ordinary overhead is roughly 200 bytes, the live table is on the order of 2 MB, before indexes, page fill, vacuum effects, and backups. The small row count is misleading: 28.8 million updates/day create WAL and dead row versions. At an illustrative 300 bytes of WAL per update, that is roughly 8.6 GB/day; actual WAL must be measured. The primary key gives a direct lookup; the first likely stress is write and lock throughput, not table size. A single very hot client may serialize on one row even if total traffic is modest.

The 10-token burst and 1-token/second refill mean a client can use 10 normal requests immediately, then about 1 sustained normal request/second. An expensive request needs 3 tokens, so a client can make about one expensive request every 3 seconds when running steadily. These values are policy examples, not a claim of suitable real-world limits.

## Part 5 — High-level system design

### Actual working project

```mermaid
flowchart LR
    C[Trusted internal caller] --> A[Spring Boot app A :8080]
    C --> B[Spring Boot app B :8081]
    A --> P[(PostgreSQL rate_bucket)]
    B --> P
```

The caller owns identity and operation classification. Each Java instance owns input validation and the token-bucket rule. PostgreSQL owns the shared row, primary-key uniqueness, token bounds, and row lock. The controller turns the service decision into HTTP 200 or 429. This split keeps the core rule readable while letting two stateless Java instances share one decision state.

For a normal `STANDARD` request, app A validates the body, locks that client's row, refills, spends 1, commits, and returns 200. For the feature, app B follows the same path but spends 3 for `EXPENSIVE`; if fewer than 3 are available, it leaves the balance intact and returns 429. The apps have no separate token caches.

### Future design option: broader deployment

```mermaid
flowchart LR
    U[External client] --> G[Authenticated API gateway]
    G --> L[Load balanced limiter instances]
    L --> S[(Authoritative state store)]
    G --> W[Protected service, only after allow]
    L -. metrics .-> M[Observability]
```

The gateway, protected service, load balancer, and observability pipeline above are **future design options**. At larger scale, an in-memory distributed store might replace PostgreSQL after measuring that PostgreSQL is the bottleneck, but that adds replication and failure semantics to learn. No such store is in this project.

## Part 6 — API design

The only API is **`POST /api/check`** on either host port. It checks and potentially consumes a permit, so `POST` is appropriate; `GET` would imply a harmless read. The request is `{ "clientId": "shop_17", "operation": "STANDARD" }` or `EXPENSIVE`. The client ID uses 1–64 letters, digits, `_`, or `-`. `operation` is required and case-sensitive. The trusted caller must derive both from authenticated context and the actual operation.

With a new client, a standard check returns HTTP 200:

```json
{"allowed":true,"clientId":"shop_17","operation":"STANDARD","cost":1,"remainingTokens":9.000000,"retryAfterSeconds":0}
```

An expensive check with insufficient credit returns HTTP 429, for example:

```json
{"allowed":false,"clientId":"shop_17","operation":"EXPENSIVE","cost":3,"remainingTokens":1.004321,"retryAfterSeconds":2}
```

The remaining balance and wait depend on elapsed time and other checks. An invalid body returns HTTP 400 such as `{"error":"INVALID_REQUEST","message":"Send JSON with clientId and operation STANDARD or EXPENSIVE."}`. An unavailable database returns HTTP 503 `{"error":"LIMITER_UNAVAILABLE","message":"Try again later."}`. There is no read-only endpoint, policy-edit endpoint, or protected-business endpoint in the project.

Calling a successful check twice **does not** have the same effect: it spends twice. A network timeout after commit is ambiguous to a caller. If the caller retries automatically, it may spend again. A production design needing safe retries would add an idempotency key and durable result record as a **future design option**; that is deliberately outside this small project.

## Part 7 — Database and data model

One table is enough because every client uses the same fixed policy and the project keeps only current state.

```sql
CREATE TABLE rate_bucket (
    client_id varchar(64) PRIMARY KEY,
    tokens numeric(20, 6) NOT NULL CHECK (tokens >= 0 AND tokens <= 10),
    updated_at timestamptz NOT NULL
);
```

`client_id` is the primary key and its built-in B-tree index supports the exact-client lookup. `tokens` permits fractional refill while retaining decimal precision. `updated_at` is the database-time point from which to calculate the next refill. There are no foreign keys: no other table exists. A second index would slow writes without helping the only query.

```mermaid
erDiagram
    RATE_BUCKET {
        varchar_64 client_id PK
        numeric_20_6 tokens
        timestamptz updated_at
    }
```

An example row is `shop_17 | 4.250000 | 2026-10-28 10:00:00+05:30`. At 10:00:02, it refills to 6.250000. An expensive request spends 3 and saves 3.250000. Weighted costs change the amount spent, not the number of tables.

The important operations run inside **one transaction**:

```sql
INSERT INTO rate_bucket (client_id, tokens, updated_at)
VALUES (?, 10, clock_timestamp())
ON CONFLICT (client_id) DO NOTHING;

SELECT tokens, updated_at FROM rate_bucket
WHERE client_id = ? FOR UPDATE;

SELECT clock_timestamp();

UPDATE rate_bucket SET tokens = ?, updated_at = ? WHERE client_id = ?;
```

The insert initializes a new bucket once. The primary key settles a race when both app instances first see the same client. `FOR UPDATE` is a row lock: a second transaction checking that client waits for the first to commit, then reads the new balance. Reading database time after that wait makes refill account for waiting time. Java computes `min(10, oldTokens + elapsedSeconds)` and deducts the fixed cost only when enough exists. The update and decision commit together. PostgreSQL documents this blocking and updated-row behavior for `FOR UPDATE` in its [explicit locking documentation](https://www.postgresql.org/docs/17/explicit-locking.html).

Without the lock, two expensive checks could both read 3.000000 and both return allowed, even though only one should. The `CHECK` constraint protects stored bounds, but by itself cannot stop two optimistic decisions from both returning allowed. The transaction and lock protect that decision.

## Part 8 — Low-level design and request flows

```mermaid
classDiagram
    class LimiterApplication
    class CheckController {+check(CheckRequest) ResponseEntity}
    class CheckRequest {+String clientId;+Operation operation}
    class CheckResponse {+boolean allowed;+BigDecimal remainingTokens;+long retryAfterSeconds}
    class Operation {+STANDARD;+EXPENSIVE;+cost() int}
    class RateLimiterService {+check(CheckRequest) CheckResponse}
    class BucketRepository {+ensureExists(String);+lock(String) Bucket;+databaseTime() Instant;+save(String,BigDecimal,Instant)}
    class ApiErrors
    CheckController --> RateLimiterService
    CheckController --> CheckRequest
    CheckController --> CheckResponse
    CheckRequest --> Operation
    RateLimiterService --> BucketRepository
    RateLimiterService --> Operation
    ApiErrors ..> CheckController
```

The controller is the HTTP layer: it accepts JSON, invokes the service, and maps allow/reject to status codes. The service is the business layer: it owns refill and weighted spending. The repository is the database layer: it executes SQL and exposes a locked bucket. Bean validation checks the body before the service runs. `ApiErrors` maps parse, validation, and database errors to understandable responses.

**Normal success:** `POST` with a new `shop_17` and `STANDARD` reaches `CheckController`; validation passes. `RateLimiterService.check` starts a transaction. `BucketRepository.ensureExists` inserts 10 tokens; `lock` reads and locks it; `databaseTime` provides the current time. The service spends 1 and `save` writes about 9. The transaction commits and the controller returns 200.

**Feature success:** A `POST` with `EXPENSIVE` reaches the same classes. `Operation.EXPENSIVE.cost()` yields 3. If the locked row has at least 3 after refill, the service subtracts all 3 and returns 200. Either app instance can handle it.

**Invalid request:** A body with `operation: "BULK"` fails JSON-to-enum conversion before the service runs. `ApiErrors.invalidBody` returns 400; PostgreSQL is not touched. A missing or malformed client ID fails bean validation and uses `invalidField`.

**Concurrent action:** Two app instances check the same client when 3 tokens remain. Both enter a transaction. One locks the row first and spends 3. The second waits, reads the committed balance, sees less than 3 (apart from tiny refill), preserves it, and returns 429.

```mermaid
sequenceDiagram
    participant A as App A
    participant P as PostgreSQL
    participant B as App B
    A->>P: SELECT bucket FOR UPDATE
    P-->>A: 3 tokens, lock held
    B->>P: SELECT same bucket FOR UPDATE
    Note over B,P: B waits
    A->>P: UPDATE balance to 0; COMMIT
    P-->>B: latest balance; lock acquired
    B->>P: UPDATE refilled balance; COMMIT
    B-->>B: Return 429 for cost 3
```

## Part 9 — System design deep dive

Each row uses the requested teaching pattern.

| Topic | Problem → example → chosen design → why → trade-off → larger scale |
|---|---|
| Likely bottleneck | Many checks update one hot client's bucket → a popular API key sends hundreds/second → row lock serializes checks → no double spending → queueing and latency → measure lock wait; later shard clients or change the authoritative store, preserving atomic per-key decisions. |
| Indexes | Looking up a client by ID on every check must be quick → 10,000 client rows → primary-key index → direct lookup → each write also maintains it → add no more indexes until another real query exists. |
| Simultaneous requests | Two instances may see the same balance → two expensive checks at 3 tokens → transaction plus `FOR UPDATE` → one sees the other's committed balance → per-client serialization → at larger scale choose a per-key atomic operation in a store designed for this workload. |
| Transaction boundary | A decision and balance must agree → return allowed then fail to save would grant a free permit → insert, lock, time read, update in one transaction → commit before response → database round trips → an atomic server-side statement could be faster but harder to teach. |
| Database outage | Shared state cannot be read → network drops → return 503 → avoids guessing a permit → protected work may become unavailable → future architecture must explicitly choose fail-open or fail-closed per operation. |
| Invalid and duplicate requests | Bad enum or repeated POST can cause wrong cost or double spending → validate enum; do not claim retry safety → only known costs enter the service → clients must handle ambiguous timeouts → add request IDs and deduplication if contract requires it. |
| Consistency | Tokens must stay between 0 and 10 and spending must be all-or-nothing → a bug subtracts 3 from 2 → service checks before subtracting; SQL constraint rejects invalid storage → clear invariant → small decimal rounding loss can accumulate under extreme per-key traffic; measure and refine precision. |
| Data growth | Billions of checks would be expensive if logged individually → store only current bucket → bounded row count per active client → no built-in audit history → add sampled metrics or separate logs if investigation needs them. |
| Redesign trigger | More app instances do not remove one database bottleneck → p99 and lock waits rise during peak → measure first → tune pool and database; then consider a different per-key store → greater operational and consistency complexity. |

The system does not do CRUD or analytics, so search indexes and read replicas are not relevant to the permit path. A stale replica cannot make authoritative permit decisions.

## Part 10 — Failures, edge cases, and trade-offs

**Concrete observations:**

- A fourth expensive check immediately after three costs 3 each sees about 1 token and gets 429; the response estimates roughly 2 seconds. Time passing between calls can change the exact balance.
- Two simultaneous checks for a new client race on the insert. The primary key permits one row; the other transaction waits as needed, then locks and updates that row.
- If the app crashes before commit, PostgreSQL rolls back the balance change. If it crashes after commit but before the HTTP response, the caller sees an ambiguous failure; retrying can spend again.
- If PostgreSQL is down, both instances return 503. An internal gateway must decide whether to block protected work or use another documented fallback; the demo itself grants no permit.
- If a caller lies about `operation` or `clientId`, it can bypass the intended policy. The demo assumes a trusted caller; production identity and classification belong at the authenticated entry point.
- A denial storm still performs a row update. This keeps refill state simple, but heavy rejected traffic can burden PostgreSQL.

| Alternative | Benefits and costs | Working choice | When the other makes sense |
|---|---|---|---|
| Fixed window counter vs token bucket | Fixed windows are easy but can allow a burst at the boundary; token buckets smooth sustained use and allow a bounded burst but need time arithmetic | Token bucket | Fixed window is acceptable for a rough low-cost limit |
| App memory vs PostgreSQL | Memory is fast but each instance makes separate decisions; PostgreSQL shares state but adds a round trip and writes | PostgreSQL | Memory works for one instance or a deliberately approximate local safety limit |
| Database clock vs app clock | App clocks avoid a query but can disagree; database time is shared but adds a query | Database time after lock | Carefully synchronized clocks and an atomic database expression may be justified for latency |
| Fail closed vs fail open | Closed preserves the limit but can reject useful work; open preserves availability but can overload downstream systems | 503 / no permit | Fail open may be a documented choice for noncritical traffic |
| Fixed cost enum vs dynamic policy | Enum is obvious and safe; dynamic policy permits live changes but needs versioning and administration | Enum | Many plans or frequent cost changes justify a policy table |

The project cannot promise a hard end-to-end limit on completed business operations because it only grants permits. A caller must obey the decision. It also cannot promise safe retries, authentication, policy customization, or high throughput from one database.

## Part 11 — How the design could scale

1. **Start:** Two or more Java instances can share PostgreSQL correctly for a learning workload. A throughput claim requires a benchmark on the actual hardware and traffic distribution.
2. **Likely first strain:** Per-check database writes, WAL/vacuum work, connection use, and row waits for hot clients. Merely adding Java instances can increase database pressure.
3. **Measure:** Check p50/p95/p99 latency, database CPU and I/O, WAL volume, connection saturation, row-lock wait, 429 rate, and per-client hot spots.
4. **First improvement:** Keep the same design and tune the PostgreSQL pool and query path; consider a single atomic SQL operation after testing correctness. Remove unused indexes and use sensible vacuum settings. This preserves simple failure semantics.
5. **Much larger scale, future design options:** Partition clients across several authoritative stores or use a distributed in-memory data store with per-key atomic scripts. This can lower latency and raise throughput, but replication, failover, and lost-state behavior become design problems. A local approximate limiter in front may reduce overload, but it cannot replace the authoritative rule when a strict shared limit is required.

Scaling is a response to measured failure of a specific target, not a reason to add components by default.

## Part 12 — Complete working Java project

The actual project is in this directory. Its complete tree is:

```text
distributed-rate-limiter/
├── .dockerignore
├── Dockerfile
├── compose.yaml
├── pom.xml
├── db/init/001_schema.sql
└── src/main/
    ├── java/dev/learning/limiter/
    │   ├── ApiErrors.java
    │   ├── BucketRepository.java
    │   ├── CheckController.java
    │   ├── CheckRequest.java
    │   ├── CheckResponse.java
    │   ├── LimiterApplication.java
    │   ├── Operation.java
    │   └── RateLimiterService.java
    └── resources/application.properties
```

`GUIDE.md` is the learning guide and is not needed to run the app. The following listings are complete snapshots of every runtime and build file.

### pom.xml

**Importance:** Build definition; Docker cannot resolve dependencies without it.

**Purpose:** Pins Java 17, Spring Boot, web, validation, JDBC and PostgreSQL.

**Connections:** Dockerfile builds it; Java imports use its libraries.

**What to notice:** Only one web framework and database driver are needed.

```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>
    <parent>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-parent</artifactId>
        <version>3.5.16</version>
        <relativePath/>
    </parent>
    <groupId>com.example</groupId>
    <artifactId>distributed-cache-limiter</artifactId>
    <version>1.0.0</version>
    <properties>
        <java.version>17</java.version>
    </properties>
    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-web</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-jdbc</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-validation</artifactId>
        </dependency>
        <dependency>
            <groupId>org.postgresql</groupId>
            <artifactId>postgresql</artifactId>
            <scope>runtime</scope>
        </dependency>
    </dependencies>
    <build>
        <plugins>
            <plugin>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-maven-plugin</artifactId>
            </plugin>
        </plugins>
    </build>
</project>
```

### Dockerfile

**Importance:** Makes a runnable app image.

**Purpose:** Builds the JAR with Maven, then runs it on Java 17.

**Connections:** compose.yaml builds it from pom.xml and src/main.

**What to notice:** The runtime image does not need Maven.

```dockerfile
FROM maven:3.9.11-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /workspace/target/distributed-cache-limiter-1.0.0.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
```

### compose.yaml

**Importance:** Starts the shared database and both app instances.

**Purpose:** Maps app A to 8080 and app B to 8081.

**Connections:** Mounts SQL and passes DB settings to application.properties.

**What to notice:** Both apps use the same database.

```yaml
services:
  db:
    image: postgres:17
    environment:
      POSTGRES_DB: limiter
      POSTGRES_USER: limiter
      POSTGRES_PASSWORD: limiter_dev_password
    volumes:
      - pgdata:/var/lib/postgresql/data
      - ./src/main/resources/schema.sql:/docker-entrypoint-initdb.d/001-schema.sql:ro
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -h 127.0.0.1 -U limiter -d limiter"]
      interval: 2s
      timeout: 3s
      retries: 20
  app:
    build: .
    environment:
      DB_URL: jdbc:postgresql://db:5432/limiter
      DB_USER: limiter
      DB_PASSWORD: limiter_dev_password
    ports:
      - "8080:8080"
    depends_on:
      db:
        condition: service_healthy
volumes:
  pgdata:
```

### .dockerignore

**Importance:** Prevents irrelevant files entering the image build.

**Purpose:** Excludes Git data, local build output, and the guide.

**Connections:** Docker reads it while building Dockerfile.

**What to notice:** The image builds from source, not a stale JAR.

```text
target
.git
.idea
*.iml
```

### db/init/001_schema.sql

**Importance:** Creates the authoritative bucket table.

**Purpose:** Defines key, token balance, timestamp, and bounds.

**Connections:** PostgreSQL runs it on a fresh volume; BucketRepository queries it.

**What to notice:** The primary key settles first-use races; CHECK protects stored bounds.

```sql
CREATE TABLE rate_bucket (
    client_id varchar(64) PRIMARY KEY,
    tokens numeric(20, 6) NOT NULL CHECK (tokens >= 0 AND tokens <= 10),
    updated_at timestamptz NOT NULL
);
```

### src/main/resources/application.properties

**Importance:** Connects Spring Boot to PostgreSQL.

**Purpose:** Reads JDBC settings from environment variables.

**Connections:** compose.yaml supplies them; JdbcTemplate uses the connection.

**What to notice:** The pool maximum is per instance.

```properties
spring.datasource.url=${DB_URL:jdbc:postgresql://localhost:5432/limiter}
spring.datasource.username=${DB_USER:limiter}
spring.datasource.password=${DB_PASSWORD:limiter_dev_password}
spring.datasource.hikari.maximum-pool-size=10
server.port=8080
```

### src/main/java/dev/learning/limiter/LimiterApplication.java

**Importance:** Starts the Java server.

**Purpose:** Bootstraps Spring and component scanning.

**Connections:** Finds the controller, service, repository, and error handler.

**What to notice:** @SpringBootApplication activates the Spring setup.

```java
package dev.learning.limiter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class LimiterApplication {
    public static void main(String[] args) {
        SpringApplication.run(LimiterApplication.class, args);
    }
}
```

**After the class:** `main` starts the embedded server; `@SpringBootApplication` marks the package root.

### src/main/java/dev/learning/limiter/Operation.java

**Importance:** Defines the selected weighted-cost feature in one place.

**Purpose:** Maps STANDARD to 1 and EXPENSIVE to 3.

**Connections:** CheckRequest parses it; RateLimiterService reads `cost()`.

**What to notice:** No caller can submit an arbitrary numeric cost.

```java
package dev.learning.limiter;

public enum Operation {
    STANDARD(1),
    EXPENSIVE(3);

    private final int cost;

    Operation(int cost) {
        this.cost = cost;
    }

    public int cost() {
        return cost;
    }
}
```

**After the class:** `cost()` returns the fixed policy price; a new operation requires reviewing caller classification.

### src/main/java/dev/learning/limiter/CheckRequest.java

**Importance:** Validates input before database work.

**Purpose:** Carries client ID and operation.

**Connections:** CheckController receives it; the service reads it.

**What to notice:** The record is immutable; validation annotations constrain fields.

```java
package dev.learning.limiter;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record CheckRequest(
        @NotBlank @Pattern(regexp = "[A-Za-z0-9_-]{1,64}", message = "must use 1-64 letters, digits, _ or -")
        String clientId,
        @NotNull Operation operation
) {}
```

**After the class:** `@NotBlank`, `@Pattern`, and `@NotNull` run because the controller uses `@Valid`.

### src/main/java/dev/learning/limiter/CheckResponse.java

**Importance:** Gives both decisions one clear response shape.

**Purpose:** Reports allowed, cost, balance, and wait estimate.

**Connections:** Service creates it; controller returns it as JSON.

**What to notice:** The wait is an estimate because other checks can spend tokens.

```java
package dev.learning.limiter;

import java.math.BigDecimal;

public record CheckResponse(
        boolean allowed,
        String clientId,
        Operation operation,
        int cost,
        BigDecimal remainingTokens,
        long retryAfterSeconds
) {}
```

**After the class:** This immutable record has no business method; its fields expose the result.

### src/main/java/dev/learning/limiter/BucketRepository.java

**Importance:** Owns the SQL and row lock needed for shared state.

**Purpose:** Creates, locks, times, and saves a bucket.

**Connections:** Service calls it; it reads and writes `rate_bucket`.

**What to notice:** The repository does not decide allow or reject.

```java
package dev.learning.limiter;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BucketRepository {
    private final JdbcTemplate jdbc;

    public BucketRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void ensureExists(String clientId) {
        // A second app may create this client at the same time. The primary key picks one row.
        jdbc.update("""
                INSERT INTO rate_bucket (client_id, tokens, updated_at)
                VALUES (?, 10, clock_timestamp())
                ON CONFLICT (client_id) DO NOTHING
                """, clientId);
    }

    public Bucket lock(String clientId) {
        // Keep this lock until the service transaction commits the new token balance.
        return jdbc.queryForObject("""
                SELECT tokens, updated_at FROM rate_bucket
                WHERE client_id = ? FOR UPDATE
                """, (rs, row) -> new Bucket(
                    rs.getBigDecimal("tokens"),
                    rs.getTimestamp("updated_at").toInstant()), clientId);
    }

    public Instant databaseTime() {
        return jdbc.queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    public void save(String clientId, BigDecimal tokens, Instant now) {
        jdbc.update("""
                UPDATE rate_bucket SET tokens = ?, updated_at = ?
                WHERE client_id = ?
                """, tokens, Timestamp.from(now), clientId);
    }

    public record Bucket(BigDecimal tokens, Instant updatedAt) {}
}
```

**After the class:** `@Repository` registers database access. `ensureExists` handles creation races; `lock` holds the row lock until commit; `databaseTime` reads the shared clock; `save` stores the balance.

### src/main/java/dev/learning/limiter/RateLimiterService.java

**Importance:** Contains the token rule and weighted spending.

**Purpose:** Refills, caps, checks, deducts, and calculates retry time.

**Connections:** Uses BucketRepository and Operation; returns CheckResponse.

**What to notice:** A denied operation spends nothing; every decision is transactional.

```java
package dev.learning.limiter;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RateLimiterService {
    private static final BigDecimal CAPACITY = new BigDecimal("10");
    private static final BigDecimal NANOS_PER_SECOND = new BigDecimal("1000000000");
    private final BucketRepository buckets;

    public RateLimiterService(BucketRepository buckets) {
        this.buckets = buckets;
    }

    @Transactional
    public CheckResponse check(CheckRequest request) {
        buckets.ensureExists(request.clientId());
        var bucket = buckets.lock(request.clientId());
        // Read database time after acquiring the lock so waiting for another request counts as refill time.
        Instant now = buckets.databaseTime();
        long elapsedNanos = Math.max(0, Duration.between(bucket.updatedAt(), now).toNanos());
        BigDecimal refill = BigDecimal.valueOf(elapsedNanos)
                .divide(NANOS_PER_SECOND, 6, RoundingMode.DOWN);
        BigDecimal available = bucket.tokens().add(refill).min(CAPACITY);
        int cost = request.operation().cost();
        boolean allowed = available.compareTo(BigDecimal.valueOf(cost)) >= 0;
        BigDecimal remaining = allowed ? available.subtract(BigDecimal.valueOf(cost)) : available;
        buckets.save(request.clientId(), remaining, now);
        long retryAfterSeconds = allowed ? 0 : BigDecimal.valueOf(cost)
                .subtract(available).setScale(0, RoundingMode.CEILING).longValueExact();
        return new CheckResponse(allowed, request.clientId(), request.operation(), cost,
                remaining, retryAfterSeconds);
    }
}
```

**After the class:** `@Service` marks business logic. `@Transactional` covers the full check. `check` reads database time after locking and subtracts the entire cost or none.

### src/main/java/dev/learning/limiter/CheckController.java

**Importance:** Exposes the permit API.

**Purpose:** Validates JSON and maps decisions to 200 or 429.

**Connections:** Uses CheckRequest, RateLimiterService, CheckResponse.

**What to notice:** The controller does not contain token arithmetic.

```java
package dev.learning.limiter;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class CheckController {
    private final RateLimiterService service;

    public CheckController(RateLimiterService service) {
        this.service = service;
    }

    @PostMapping("/api/check")
    public ResponseEntity<CheckResponse> check(@Valid @RequestBody CheckRequest request) {
        CheckResponse result = service.check(request);
        return ResponseEntity.status(result.allowed() ? HttpStatus.OK : HttpStatus.TOO_MANY_REQUESTS)
                .body(result);
    }
}
```

**After the class:** `@RestController` returns JSON; `@PostMapping` binds the route; `@RequestBody` parses JSON; `@Valid` triggers validation.

### src/main/java/dev/learning/limiter/ApiErrors.java

**Importance:** Returns understandable 400 and 503 errors.

**Purpose:** Maps validation, parsing, and database exceptions.

**Connections:** Handles errors from the controller and its dependencies.

**What to notice:** Database failure never grants a permit.

```java
package dev.learning.limiter;

import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class ApiErrors {
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> invalidField(MethodArgumentNotValidException error) {
        var fieldError = error.getBindingResult().getFieldErrors().get(0);
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_REQUEST",
                "message", fieldError.getField() + " " + fieldError.getDefaultMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, String>> invalidBody() {
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_REQUEST",
                "message", "Send JSON with clientId and operation STANDARD or EXPENSIVE."));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<Map<String, String>> databaseUnavailable() {
        // A permit cannot be safely granted when the shared decision store is unavailable.
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "error", "LIMITER_UNAVAILABLE", "message", "Try again later."));
    }
}
```

**After the class:** `@RestControllerAdvice` applies the handlers across controllers; `@ExceptionHandler` selects error types. Each method returns one stable response.

## Part 13 — Run, verify, and explore

Run these commands in **PowerShell 7** from the `distributed-rate-limiter` directory. Docker Engine with Compose must be installed and running. The first build needs an internet connection for images and Maven dependencies. The [Spring Boot SQL documentation](https://docs.spring.io/spring-boot/reference/data/sql.html) describes the JDBC datasource settings used here; the pinned [Spring Boot 3.5.16 release](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/) supports the build.

**1. Prepare and enter the project.** In the parent workspace:

```powershell
Set-Location '.\distributed-rate-limiter'
docker --version
docker compose version
```

The last two commands should print versions. All later commands assume this directory, where `compose.yaml` lives.

**2. Build and start PostgreSQL and both apps.**

```powershell
docker compose up --build -d
```

This builds one Java application image and starts `db`, `app-a`, and `app-b`. On a fresh database volume, PostgreSQL executes `db/init/001_schema.sql`. The apps wait for the database health check. A successful command exits without a build error and prints containers as started.

**3. Check startup.**

```powershell
docker compose ps
docker compose logs --tail=25 app-a app-b
```

Expect three running services and Spring messages saying the application started. `app-a` listens on `localhost:8080`; `app-b` listens on `localhost:8081`.

**4. Make a normal successful request.** Use a fresh client ID each time you repeat the exercise.

```powershell
$body = @{ clientId = 'normal_1'; operation = 'STANDARD' } | ConvertTo-Json -Compress
$r = Invoke-WebRequest -Uri 'http://localhost:8080/api/check' -Method Post -ContentType 'application/json' -Body $body
$r.StatusCode
$r.Content
```

Expect `200` and a response like `{"allowed":true,"clientId":"normal_1","operation":"STANDARD","cost":1,"remainingTokens":9.000000,"retryAfterSeconds":0}`. The initial bucket is full, so this first check spends 1. The exact formatting of the decimal may differ.

**5. Exercise weighted costs across both instances.** Run the loop promptly with a new ID:

```powershell
$body = @{ clientId = 'weighted_1'; operation = 'EXPENSIVE' } | ConvertTo-Json -Compress
1..4 | ForEach-Object {
    $port = if ($_ % 2 -eq 1) { 8080 } else { 8081 }
    $r = Invoke-WebRequest -SkipHttpErrorCheck -Uri "http://localhost:$port/api/check" -Method Post -ContentType 'application/json' -Body $body
    "attempt $_ via $port -> $($r.StatusCode) $($r.Content)"
}
```

Usually the first three calls return 200, with balances near 7, 4, and 1. The fourth returns 429 because it needs 3 tokens and fewer than 3 have refilled. The loop alternates app A and app B, proving that their state is shared. If the loop takes more than about two seconds, refill may allow the fourth; rerun with another fresh client ID.

**6. Reproduce invalid input.**

```powershell
$bad = @{ clientId = 'wrong_1'; operation = 'BULK' } | ConvertTo-Json -Compress
$r = Invoke-WebRequest -SkipHttpErrorCheck -Uri 'http://localhost:8080/api/check' -Method Post -ContentType 'application/json' -Body $bad
$r.StatusCode
$r.Content
```

Expect 400 and `INVALID_REQUEST`. `BULK` is not in the enum, so no bucket row is created. A database-outage check is possible by stopping `db`, but it also interrupts both apps and depends on timing; the error mapping returns 503 when a JDBC operation fails.

**7. Inspect PostgreSQL state.**

```powershell
docker compose exec -T db psql -U limiter -d limiter -c "SELECT client_id, tokens, updated_at FROM rate_bucket ORDER BY client_id;"
```

Expect one row for `normal_1` and one for `weighted_1`; expect no `wrong_1`. The displayed balances are the values after the last checks. Merely waiting does not change a stored row: refill is calculated on the next check.

**8. Stop the project.**

```powershell
docker compose down
```

This stops and removes the containers but keeps the named PostgreSQL volume. Use new client IDs on later runs so the first-request examples remain clear.

**Likely setup fixes.** If `docker` is not recognized, install/start Docker Desktop or another Docker Engine with Compose and open a new terminal. If 8080 or 8081 is occupied, change only the host side of the corresponding port mapping in `compose.yaml` and use that port in the commands. If startup fails, inspect `docker compose logs db app-a app-b`. If you edited the schema after the first startup, remember that PostgreSQL initialization files run only on a new data volume; make a deliberate migration or reset the local demo volume after saving anything you need.

## Part 14 — Connect design to implementation

| System design decision | Why it matters | Diagram or database element | Code file and method | How to observe it running |
|---|---|---|---|---|
| Shared authoritative state | Both instances must agree | Both arrows into `rate_bucket` | `BucketRepository.lock` / `save` | Alternate 8080 and 8081; inspect one row |
| Token bucket refill | Bounded burst, steady recovery | `tokens`, `updated_at` | `RateLimiterService.check` | Wait after a denial, then check again |
| **Weighted request costs** | Expensive operations spend more | Same bucket, cost 1 or 3 | `Operation.cost`, `RateLimiterService.check` | Four `EXPENSIVE` attempts; fourth normally 429 |
| Row lock and transaction | No double spending | `SELECT ... FOR UPDATE` | `BucketRepository.lock`, `@Transactional check` | Concurrent requests cannot both consume the last 3 tokens |
| Primary key on client | One bucket even on first-use race | `client_id PRIMARY KEY` | `ensureExists` | Database shows one row per client |
| Database time after lock | App clock skew cannot change refill | `updated_at` | `databaseTime`, `RateLimiterService.check` | Different app ports produce consistent shared balance |
| Validation and errors | Reject bad or unsafe requests | API input rules | `CheckRequest`, `ApiErrors` | `BULK` returns 400; DB failure returns 503 |

**What the project demonstrates:** shared decisions across two Java instances, token refill, atomic weighted spending, one locked row per client, and understandable responses.

**Discussed but not implemented:** authentication, gateway classification, protected work, configurable client plans, metrics pipeline, a load balancer, idempotent retries, alternative stores, and multi-region failover. They would obscure the core transaction lesson and need additional infrastructure or contracts.

**Build next:** Add a small load generator that sends concurrent requests for one client and many clients, then measure p95 latency and PostgreSQL lock wait. This teaches where the design stops scaling without changing the permit rule.

## Part 15 — Interview questions and answers

Start with definitions. A **token bucket** is a balance with a maximum size: requests spend tokens, and time gradually refills them. A **transaction** is a group of database steps that commits together or rolls back together. A **row lock** makes other transactions wait before changing or locking that same row. **Idempotent** means repeating a call has the same effect as calling once.

### Beginner: scope, flow, API, and Java

**1. What does this system do?**

**Simple answer:** It decides whether a client may make another request now, using a shared token balance.

**Understand it:** A client with 2 tokens can make a 1-token request, but not a 3-token request.

**Follow-up — Why “distributed”?** Two Java instances use the same PostgreSQL row, so they do not grant separate allowances.

**2. Who calls the API?**

**Simple answer:** A trusted internal service, such as an API gateway, calls it before protected work.

**Understand it:** The demo only makes the permit decision; the gateway and protected work are future design options.

**Follow-up — Can a browser call it directly?** Technically yes in the demo, but that would let it claim a different client or cheaper operation; production needs authenticated classification.

**3. What is a token bucket?**

**Simple answer:** It is a capped balance that refills over time and pays for requests.

**Understand it:** Our bucket holds at most 10 tokens and gains 1 per second.

**Follow-up — Why cap it?** Without a cap, an idle client could accumulate an unbounded burst.

**4. What is the core API?**

**Simple answer:** `POST /api/check` takes a client ID and operation and returns allow or reject.

**Understand it:** It is POST because an allowed check changes the stored balance.

**Follow-up — Why not GET?** GET is expected to be a safe read; this call spends tokens.

**5. What does HTTP 429 mean here?**

**Simple answer:** The operation is rate limited; the response says how many tokens remain and gives a wait estimate.

**Understand it:** If an expensive request costs 3 and only 1 token remains, about 2 seconds of refill are needed.

**Follow-up — Is the wait guaranteed?** No; other requests may spend tokens during that time.

**6. What do the Java layers do?**

**Simple answer:** The controller handles HTTP, the service applies the token rule, and the repository runs SQL.

**Understand it:** The controller never calculates refill; the repository never chooses allow or reject.

**Follow-up — Where does weighted cost live?** `Operation` defines cost and `RateLimiterService` applies it.

**7. Why use two app containers?**

**Simple answer:** They show that the decision works when separate Java processes share PostgreSQL.

**Understand it:** Alternating ports 8080 and 8081 changes the same bucket.

**Follow-up — Does Compose load balance?** No. The demo calls each port directly; a load balancer is a future option.

**8. What does Docker Compose provide?**

**Simple answer:** It starts PostgreSQL and both Java instances with the right connection settings.

**Understand it:** The app containers connect to `db:5432` on Compose's internal network.

**Follow-up — Why wait for a health check?** It avoids starting the apps before PostgreSQL accepts connections.

### Intermediate: data, concurrency, capacity, failures

**9. Why is there only one table?**

**Simple answer:** The project needs current bucket state, and all clients share one fixed policy.

**Understand it:** We do not store every check or a plan table.

**Follow-up — When add a policy table?** When clients need different limits or policy changes without redeployment.

**10. What does the primary key do?**

**Simple answer:** It guarantees one bucket row per client and gives a fast lookup by client ID.

**Understand it:** Two first requests can try to insert the same ID; one row wins.

**Follow-up — Why no second index?** The only query uses the primary key, and extra indexes cost writes.

**11. Why store fractional tokens?**

**Simple answer:** Refill happens continuously, not only at whole-second boundaries.

**Understand it:** Half a second adds about 0.5 token.

**Follow-up — Why decimal instead of floating point?** Decimal gives predictable stored precision for the balance.

**12. Why use a transaction?**

**Simple answer:** Reading, deciding, and saving must be one database unit.

**Understand it:** If the app fails before commit, the balance change rolls back.

**Follow-up — Does the HTTP response roll back too?** No; the response is sent after the service transaction returns, but a crash after commit can leave the caller unsure whether it succeeded.

**13. Why lock a row?**

**Simple answer:** It stops two instances from spending the same tokens at once.

**Understand it:** The second check waits, then reads the first one's committed balance.

**Follow-up — Does every client block every other client?** No; checks for different client rows can proceed independently.

**14. Why ask PostgreSQL for time after the lock?**

**Simple answer:** Both app instances use one clock, and waiting for a lock counts as elapsed refill time.

**Understand it:** App A and B may have clocks a little apart; PostgreSQL's timestamp avoids that disagreement.

**Follow-up — What is the cost?** One extra database query per check.

**15. What happens if PostgreSQL is unavailable?**

**Simple answer:** The app returns 503 and does not grant a permit.

**Understand it:** It cannot know the shared balance safely.

**Follow-up — Could production fail open?** Yes, if availability matters more than strict limiting, but that policy must be explicit and protect downstream capacity.

**16. What happens if a check is retried?**

**Simple answer:** It may spend tokens again; this demo is not idempotent.

**Understand it:** A first request may commit even if its response is lost.

**Follow-up — How would you fix that?** Accept a unique request ID and store the previous result so a retry returns it without spending again; that is a future design option.

**17. How did you estimate traffic?**

**Simple answer:** I assumed 10,000 active clients at 2 checks per minute, or about 333 checks per second on average.

**Understand it:** Multiply clients by each client's rate, then divide by 60.

**Follow-up — What if traffic is bursty?** Plan for a higher peak; I used 5×, about 1,667 checks per second, and would verify with measurements.

**18. What grows faster: rows or writes?**

**Simple answer:** Writes. There is one row per active client but potentially millions of checks per day.

**Understand it:** Repeated updates create WAL and old row versions.

**Follow-up — What would you watch?** Database I/O, WAL volume, vacuum work, and check latency.

**19. What is the likely hot spot?**

**Simple answer:** A very busy client's row, because all its checks serialize on that row.

**Understand it:** Adding app instances cannot make one row lock execute in parallel.

**Follow-up — What metric shows it?** Row-lock wait time and high p99 latency for hot clients.

**20. Why not read from a replica?**

**Simple answer:** A replica may be behind and grant a permit using stale tokens.

**Understand it:** A limiter decision must use authoritative current state.

**Follow-up — Could a replica serve a dashboard?** Yes, if the dashboard tolerates stale data; that is outside this permit path.

**21. Why not keep tokens in each app's memory?**

**Simple answer:** Each instance would have a different balance and could over-allow.

**Understand it:** Two servers each starting at 10 could allow 20 requests total.

**Follow-up — When is memory okay?** For one instance or an intentionally approximate local guard, not this strict shared rule.

### Dedicated feature questions: weighted request costs

**22. Why choose weighted costs?**

**Simple answer:** It makes costly operations consume more of the same allowance.

**Understand it:** Three reports cost 9 tokens, whereas three status checks cost 3.

**Follow-up — Why not custom plans?** They need policy storage and administration, which would distract from atomic spending.

**23. Where is a cost defined?**

**Simple answer:** `Operation` maps STANDARD to 1 and EXPENSIVE to 3.

**Understand it:** The API accepts a known operation name, not a free-form cost number.

**Follow-up — Can clients claim STANDARD for an expensive call?** The demo trusts its caller; a production gateway must derive the operation from the actual endpoint.

**24. How is cost applied?**

**Simple answer:** After refill, the service spends the whole cost if enough tokens exist; otherwise it spends none.

**Understand it:** A 3-token operation cannot take 2 tokens and partly succeed.

**Follow-up — Does a denial still save anything?** It saves the refilled balance and timestamp, but does not deduct the cost.

**25. What happens at exactly 3 tokens?**

**Simple answer:** One expensive request is allowed and leaves 0 tokens.

**Understand it:** The comparison is “available at least cost.”

**Follow-up — What if 2.999999 tokens remain?** It is rejected until enough time refills the small difference.

**26. What if two expensive requests arrive with 3 tokens?**

**Simple answer:** One gets the row lock, spends 3, and the other sees the new balance and is rejected.

**Understand it:** Without locking, both might read 3 and incorrectly both succeed.

**Follow-up — What if enough time passes while waiting?** The second may gain refill credit; the decision uses database time after it acquires the lock.

**27. How is the wait estimate calculated?**

**Simple answer:** It rounds up the missing tokens divided by the refill rate.

**Understand it:** A cost of 3 with 1.2 tokens needs 1.8 seconds, so the response says 2.

**Follow-up — Why round up?** Rounding down could suggest retrying before enough tokens exist.

**28. How does the data model support the feature?**

**Simple answer:** One decimal balance supports spending different amounts; no extra table is needed for fixed costs.

**Understand it:** The row stores state, while the enum stores policy.

**Follow-up — What if costs change often?** Move versioned policy to storage and define which policy applies to an in-flight request.

**29. What is the feature's biggest limitation?**

**Simple answer:** The caller must honestly identify the operation; the demo does not authenticate it.

**Understand it:** A dishonest direct caller could send STANDARD for a report.

**Follow-up — How would you close that gap?** Put classification in the authenticated gateway or protected service, where the external client cannot choose it.

**30. How would you describe this honestly in an interview?**

**Simple answer:** I built a two-instance Java and PostgreSQL token bucket that atomically spends 1 or 3 tokens based on operation type.

**Understand it:** Mention the row lock, shared database, and 429 behavior, then state that authentication and gateway enforcement are future work.

**Follow-up — What would you test next?** Concurrent last-token checks and latency under a hot client versus many separate clients.

### Short mock interview walkthrough

“I assumed an internal gateway needs one shared decision across multiple Java instances. Each client has a token bucket of capacity 10, refilling at one token per second. The gateway would identify the client and operation. The demo exposes a check API on two Java instances, both using one PostgreSQL table. A check creates the row if needed, locks it in a transaction, reads database time, refills, and either spends the full cost or rejects. It returns 200 or 429. The special feature is weighted cost: a normal operation spends 1 token and a costly one spends 3. That prevents a client from using its full burst on ten costly reports. The row lock prevents two instances from spending the same last tokens. The design is easy to reason about but every check writes to PostgreSQL, so I would measure lock wait, WAL, and p99 latency before choosing a more complex store.”

If asked to go deeper: “With 3 tokens and two simultaneous expensive requests, one transaction locks and spends 3. The second waits, sees the new balance, and rejects unless enough time has refilled. A failed database call returns 503 because I cannot safely grant a permit. A retry after a lost response can spend twice; safe retries would need an idempotency record.”

If assumptions change, reason from the invariant first: **one client must not spend more tokens than the authoritative bucket contains**. Then revisit traffic volume, hot-key distribution, acceptable error policy, and how strictly the caller must be authenticated.

## Final feature traceability checklist

| Requirement | Architecture | API | Database | Java files | Runnable demonstration | Interview questions |
|---|---|---|---|---|---|---|
| `EXPENSIVE` spends 3 tokens atomically | Both app instances use one shared PostgreSQL store | `POST /api/check`, `operation: EXPENSIVE`, 200 or 429 | `rate_bucket`, primary key, `FOR UPDATE`, transaction | `Operation.cost`, `RateLimiterService.check`, `BucketRepository.lock/save`, `CheckController.check` | Four rapid checks alternate 8080/8081; inspect one row | 22–30 cover why, behavior, concurrency, data, limits, evolution |

## Final consistency check

- [x] System design comes before code and has the most explanation.
- [x] Exactly one title-specific feature was selected: weighted request costs.
- [x] The feature is useful, small enough to build, and implemented.
- [x] It appears in requirements, architecture, API, schema, Java, run example, and interview answers.
- [x] The actual-project diagrams match the files, two app instances, one API, and one table.
- [x] Every runtime/build file has importance, purpose, connections, and a learning point.
- [x] Code comments explain decisions instead of restating lines.
- [x] The running system requires Java, PostgreSQL/SQL, and Docker; Maven is only a Java build tool inside Docker.
- [x] Commands, paths, ports, field names, and responses match the project.
- [x] Interview answers start simply and explain the underlying reason.
