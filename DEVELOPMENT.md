# Systivex Development Guide

Scope: **control plane (Phases 0–1) + target services (Phases 2A–2B) +
telemetry pipeline (Phase 3A) + twin observation (Phase 4) + operator console
(Phase 13 S1–S5 merged; S5 implemented, automated-verified, merged via PR #20,
and local live-verified 2026-11-03; plus the D48-authorized, fixture-only Phase
14 S2 Slice 4 preview merged via PR #55 on 2026-11-26; local development only)**.
§§1–7 cover the control plane in `backend/`; §8 covers the target services in
`backend/target-services/`; §9 covers the local telemetry
infrastructure in `observability/`; §10 covers twin synchronization; §18 covers
the local-development-only React console in `frontend/`.
No cache or AI runtime is required yet; the frontend is optional and only
needed for console work.

## 1. Prerequisites

| Requirement | Version / note | Status |
|---|---|---|
| JDK | **21** (e.g. `21.0.10 LTS`) | Required. Project compiles with `release 21`. |
| Maven | Wrapper-provided (3.9.16 via `./mvnw`) | No separate install needed |
| OS / shell | Windows 10/11 + PowerShell 5.1 (verified); any OS with JDK 21 works | — |
| PostgreSQL | 18.x locally (`systivex` + 3 target dbs, see §8a) | Required to run; tests use Testcontainers instead |
| Docker | Docker Desktop (daemon running) | Required for `./mvnw test` (Testcontainers spins up PG 18) and for the Phase 3A telemetry collector (`observability/`) |
| Redis | **Not required** in this phase | Deferred, only when justified |
| Ollama / Spring AI | **Not required** in this phase | Deferred |
| Node / React | **24 LTS** (`frontend/.nvmrc`) | Optional — Phase 13 S1–S5 console and the D48-authorized Phase 14 S2 Slice 4 fixture-only preview (§18); not needed for backend work |
| K8s / brokers | **Not required** (services run locally, not containerized) | Deferred |

> Environment setup (2026-09-28, updated): the machine default `JAVA_HOME`/PATH
> points at JDK 17, which **cannot** build this project. This is solved
> workspace-locally — no global change, Java 17 projects unaffected:
>
> - **Inside VS Code:** `.vscode/settings.json` (local-only, git-ignored; see the
>   tracked template `.vscode/settings.json.example`) pins the Java extension to
>   `C:\Program Files\Java\jdk-21.0.10` and injects `JAVA_HOME` + a prepended
>   JDK 21 `bin` entry into every **new** integrated terminal. Just open the
>   `Systivex` folder, kill any old terminal (trash-can icon), and open a new
>   one (`Ctrl+Shift+\``) — `java -version` must report 21.x.
> - **Outside VS Code** (standalone PowerShell/cmd): set it manually per session:
>
> ```powershell
> $env:JAVA_HOME="C:\Program Files\Java\jdk-21.0.10"
> $env:Path="C:\Program Files\Java\jdk-21.0.10\bin;" + $env:Path
> ```

Verify:

```powershell
& "$env:JAVA_HOME\bin\java.exe" -version   # expect 21.x
./mvnw -version                             # expect Java version: 21.x
```

## 2. Layout

```text
backend/
├── pom.xml            # spring-boot-starter-parent 4.1.1, java.version 21
├── mvnw / mvnw.cmd / .mvn/wrapper/
└── src/
    ├── main/java/com/soubhagya/systivex/
    │   ├── SystivexApplication.java
    │   └── twin/{model,repository,service,api}/
    ├── main/resources/
    │   ├── application.properties                 # LOCAL ONLY, git-ignored
    │   ├── application.example.properties         # tracked safe template
    │   └── db/migration/V1__create_system_twin.sql
    └── test/java/com/soubhagya/systivex/  # unit + Testcontainers integration tests
```

Backend coordinates: `com.soubhagya:systivex:0.0.1-SNAPSHOT`.
Active dependencies: `webmvc`, `validation`, `actuator`, `data-jpa`, `flyway`
(+ `flyway-database-postgresql`, `postgresql` driver,
`spring-boot-starter-opentelemetry`, `micrometer-registry-prometheus`,
`opentelemetry-logback-appender-1.0` for the Phase 3B-2 Loki sink,
`spring-boot-starter-security` + `spring-boot-starter-oauth2-resource-server`
for Phase 10 JWT authentication;
test: `webmvc-test`, `restclient-test`, `testcontainers-postgresql`,
`spring-security-test`).
Phase 4 adds no dependencies.
Do not add more without a recorded decision.

## 2a. Local database setup (once per machine, never committed)

The app expects PostgreSQL 18 on `localhost:5432` with database `systivex`
and user `systivex_app` (owner of the database so Flyway can migrate).
Create them with your admin credentials; the app password itself lives only
in your shell session, never in a file:

```powershell
$env:SYSTIVEX_DB_PASSWORD="<your local systivex_app password>"
```

`backend/src/main/resources/application.properties` reads
`spring.datasource.password=${SYSTIVEX_DB_PASSWORD:}` and is git-ignored —
verify with `git check-ignore` if unsure. The tracked
`application.example.properties` shows the same shape with no secrets.
Flyway migrates automatically at startup; Hibernate only validates
(`ddl-auto=validate`). Never set `update`/`create`/`create-drop` here.

## 3. Maven Wrapper commands

All commands run from `backend/`. In a **new** VS Code integrated terminal the
JDK 21 environment is automatic (workspace settings); in an external shell,
export `JAVA_HOME`/PATH first (see §1).

```powershell
cd backend

# run the test suite
./mvnw test

# full build (runs tests, produces executable jar)
./mvnw package

# build without tests (not a substitute for ./mvnw test in verification)
./mvnw -q package -DskipTests

# start the backend (foreground, Tomcat on :8080)
./mvnw spring-boot:run
```

## 4. How to run tests

```powershell
cd backend
$env:JAVA_HOME="C:\Program Files\Java\jdk-21.0.10"
$env:Path="C:\Program Files\Java\jdk-21.0.10\bin;" + $env:Path
./mvnw test
```

Expected (verified 2026-11-03 for Phase 13 S5): full suite green — **398
tests, 0 failures/errors**, including service unit tests and
Testcontainers-backed migration, repository, and API integration tests.
S5 is frontend-only and changes no backend test. The suite includes
2 observability tests (tracing active, health UP),
20 Phase 4 observation tests (scanner mapping/fail-closed, sync
idempotency/ownership/rollback, HTTP trigger, loopback guard),
37 Phase 5 impact tests (18 deterministic BFS unit tests + 19 HTTP/API
integration tests against the real 15/18 graph),
41 Phase 6 telemetry tests (15 Prometheus-parser + 9 health-parser pure
unit tests, 12 transactional service tests, 5 HTTP/API tests with a fake
source — no live collector),
36 Phase 7 risk tests (24 pure rule-unit tests + 14 HTTP/API tests against
the real 15/18 graph — no live services), Phase 8/9 simulation + policy
unit suites and controller slices (Docker-gated HTTP suites included),
and 31 Phase 10 security tests (role-mapping + fail-closed config unit
tests plus real-HTTP JWT authentication/authorization tests with locally
generated test keys — not live IdP verification). Docker Desktop must be
running; the developer's local database is never touched by tests.

## 5. How to start the backend

```powershell
cd backend
$env:JAVA_HOME="C:\Program Files\Java\jdk-21.0.10"
$env:Path="C:\Program Files\Java\jdk-21.0.10\bin;" + $env:Path
$env:SYSTIVEX_DB_PASSWORD="<your local systivex_app password>"
./mvnw spring-boot:run
```

Expected startup (verified): Spring Boot `v4.1.1`, Tomcat `11.0.24` on port `8080`,
Flyway migrates `V1` on first boot, Hibernate validates, then
`Started SystivexApplication`.

> On this machine the protected local
> `backend/src/main/resources/application.properties` sets `server.port=8090`,
> so the control plane listens on `127.0.0.1:8090`. Run the console with
> `SYSTIVEX_BACKEND_PORT=8090` (§18) to proxy to it. The protected file itself
> must not be edited.

Health check:

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/actuator/health" | ConvertTo-Json
# {"status":"UP","groups":["liveness","readiness"]} (shape may vary; "status":"UP" is the assertion)
```

Only `health` and `prometheus` actuator endpoints are exposed under
`/actuator` (Phase 3A; previously health only). Health is anonymous and
exposes status only (`show-details=never`); Prometheus requires a
`TWIN_READ` bearer token (Phase 10 monitoring policy); every other
actuator path is denied.
The twin API lives under `/api/v1/twin/entities` and
`/api/v1/twin/relationships` (create/get/list, JSON, 400/404/409 on misuse)
— every call needs a JWT bearer token with the endpoint's role
(see §16).

## 6. What is NOT needed yet

- No service containers or orchestration; the only Compose file is
  `observability/docker-compose.yml` (telemetry collector, §9).
- No Redis connection, no vector database, no broker.
- No `OLLAMA_*` configuration, no model pull.
- No `frontend/` install or build for backend work (the console in §18 is
  optional and local-development-only).

If a future milestone introduces any of these, this guide must be updated
at the same time as the code — docs must reflect reality.

## 7. Contribution rules for this phase

1. Do not add dependencies unless required for the current phase (recorded in `DECISIONS.md`).
2. Do not create placeholder packages or speculative modules.
3. Do not add Docker Compose, Redis/AI configuration, or frontend work beyond
   the Phase 13 S1–S5 console and the D48-authorized Phase 14 S2 Slice 4
   fixture-only preview (see §18). S5 is limited to the two D37 advisory
   POSTs and adds no backend or mutation surface.
4. Do not weaken tests to make them pass.
5. Do not claim features work unless verified by `./mvnw test` / startup / endpoint check.
6. Never commit `application.properties`, credentials, or machine-local settings.
7. Keep target services free of control-plane code (and vice versa) — the only
   link between them today is documentation.

## 8. Target services (Phase 2B)

Four standalone services under `backend/target-services/`. Each has its own
`pom.xml`, Maven wrapper, and application class — build and run each from its
own directory with the same JDK 21 setup as §1. Order, payment, and inventory
need their own PostgreSQL database (gateway stays stateless); tests use
Testcontainers, so Docker must be running for `./mvnw.cmd test`.

| Service | Directory | Port | Database / user |
|---|---|---|---|
| gateway-service | `backend/target-services/gateway-service/` | 8081 | — (none) |
| order-service | `backend/target-services/order-service/` | 8082 | `order_db` / `order_app` |
| payment-service | `backend/target-services/payment-service/` | 8083 | `payment_db` / `payment_app` |
| inventory-service | `backend/target-services/inventory-service/` | 8084 | `inventory_db` / `inventory_app` |

### 8a. Local target-database setup (once per machine, never committed)

The bootstrap script `backend/target-services/create-target-databases.sql`
creates the three databases and application users (each database owned by its
user). It contains **no passwords** — supply one per service on the command
line — never touches the control-plane `systivex` database, and issues no
destructive commands. Run it as a PostgreSQL superuser (e.g. `postgres`):

```powershell
$env:PGPASSWORD = "<your local postgres superuser password, never committed>"
& psql -h localhost -U postgres `
  -v order_pw="<choose a local order_app password>" `
  -v payment_pw="<choose a local payment_app password>" `
  -v inventory_pw="<choose a local inventory_app password>" `
  -f backend/target-services/create-target-databases.sql
Remove-Item Env:\PGPASSWORD
```

Then export the three service passwords for every shell that runs a service
(the live `application.properties` files are git-ignored and read them only
from the environment — same convention as the control plane):

```powershell
$env:ORDER_DB_PASSWORD="<your local order_app password>"
$env:PAYMENT_DB_PASSWORD="<your local payment_app password>"
$env:INVENTORY_DB_PASSWORD="<your local inventory_app password>"
```

The tracked `application.example.properties` in each service shows the same
shape with no secrets. Flyway migrates automatically at startup (inventory
also seeds `SKU-1001 × 10` units of clearly-marked dev stock via `V2`);
Hibernate only validates (`ddl-auto=validate`). Never set
`update`/`create`/`create-drop` here.

### 8b. Build, test, run (per service)

First run per service (same pattern for order/payment/inventory — example
shown once):

```powershell
cd backend/target-services/order-service
Copy-Item src/main/resources/application.example.properties src/main/resources/application.properties
$env:JAVA_HOME="C:\Program Files\Java\jdk-21.0.10"
$env:Path="C:\Program Files\Java\jdk-21.0.10\bin;" + $env:Path
./mvnw.cmd clean test
./mvnw.cmd -q package -DskipTests
```

The live `application.properties` is git-ignored (same convention as the
control plane); the tracked `.example` file is the template. No secrets exist
in tracked files — ports, downstream URLs, and datasource URLs/usernames are
safe to commit; passwords arrive only via `ORDER_DB_PASSWORD`,
`PAYMENT_DB_PASSWORD`, `INVENTORY_DB_PASSWORD`.

Each target service also ships a fail-closed loopback guard
(`LoopbackBindingConfiguration`). It runs as the last web-server factory
customizer, so it sees the fully bound `ServerProperties`: an unset
`server.address` becomes `127.0.0.1`, while wildcard or non-loopback values
fail startup before the connector opens. The guard therefore cannot be
bypassed by ignored `application.properties`, active profiles,
`SERVER_ADDRESS`, CLI arguments, or `SPRING_APPLICATION_JSON`; the tracked
examples also set `server.address=127.0.0.1` explicitly. Non-loopback
exposure requires authentication and a recorded review, not a local override.

When `management.server.port` differs from `server.port`, Boot creates a
separate management child context. Each service registers a
`@ManagementContextConfiguration(ManagementContextType.CHILD)` through
`META-INF/spring/org.springframework.boot.actuate.autoconfigure.web.ManagementContextConfiguration.imports`.
That child customizer applies the same binding rule to
`management.server.address`: unset becomes `127.0.0.1`, and wildcard or
non-loopback values fail startup. When management uses the same port, the
main guard covers the single connector.

Run all four (one shell each, inventory/payment first, then order, then
gateway — or any order; each waits on its own port):

```powershell
./mvnw.cmd spring-boot:run   # from each service directory
```

Health: `GET http://localhost:808{1..4}/actuator/health` → `{"status":"UP"}`.

Checkout (verified end to end over real HTTP against real databases):

```powershell
Invoke-RestMethod -Uri "http://localhost:8081/api/v1/checkout" -Method Post `
  -Body (@{productId="SKU-1001"; quantity=1; customerId="CUST-1001"; amount=1499.00} | ConvertTo-Json) `
  -ContentType "application/json" | ConvertTo-Json
# -> {"orderId":"...","status":"CONFIRMED",...} with reservationId + authorizationId
```

Optional idempotency (the header is accepted on `POST /api/v1/checkout` and on
order-service's `POST /api/v1/orders`, and is forwarded unchanged):

```powershell
$headers = @{ "Idempotency-Key" = [guid]::NewGuid().ToString() }
Invoke-RestMethod -Uri "http://localhost:8081/api/v1/checkout" -Method Post -Headers $headers `
  -Body (@{productId="SKU-1001"; quantity=1; customerId="CUST-1001"; amount=1499.00} | ConvertTo-Json) `
  -ContentType "application/json" | ConvertTo-Json
# repeat the same call with the same header -> the same orderId, no second
# reservation and no second authorization. The same header with a different
# body -> 409 IDEMPOTENCY_KEY_CONFLICT. Without the header -> the old
# behaviour, one attempt per request.
```

Behavior notes (persistent, Phase 2B): inventory rejects quantities above
stored stock (422, seeded `SKU-1001` holds 10 — so quantity 99 fails while 1
succeeds), payment declines amounts above 5000.00 (422), dead downstream
surfaces as 503 at order level and 502 at gateway level. Both rejections are
recorded in their service's database. Checkout is not atomic across the three
databases (see `ARCHITECTURE.md` §4): a FAILED order can coexist with a
standing reservation.

Amount precision is part of the API contract: both the gateway and
order-service validate `amount` against the order schema's NUMERIC(12,2) with
`@Digits(integer = 10, fraction = 2)` plus `@DecimalMin("0.01")` — 10 integer
digits, at most 2 fractional digits, positive. More precision is rejected with
400 before any order, inventory or payment operation. Replay guarantees JSON
numeric equality, not byte-identical response bytes: an amount sent as
`1499.0` comes back as `1499.00` on replay because it is read from the
two-decimal column.

Tests (211 total across the four services, Testcontainers PostgreSQL, no local databases touched): gateway 38, order 100, payment 34, and inventory 39.
The standalone exception-handler contract tests can also be run individually from each
service directory, for example `./mvnw.cmd -B "-Dtest=GatewayExceptionHandlerContractTest" test`;
those focused runs need no Docker or Testcontainers. The full `./mvnw.cmd test` suites still
use Testcontainers PostgreSQL.
Each service has real-HTTP boundary tests — inventory/payment/order boot against
throwaway containers (Flyway-migrated, so migration startup is covered),
order/gateway tests stub only the downstream side with loopback stub servers.
Inventory additionally covers stock-decrease persistence, rejection paths, a
concurrent-reserve locking test, and repository constraint behavior. Each
service also has an observability test: Prometheus exposition plus business
counters, and (gateway/order) W3C traceparent propagation to stubbed
downstream hops — no collector needed for tests. Order-service additionally
has two telemetry privacy tests proving downstream 4xx bodies never reach
recorded span data (positive span-event assertions plus a negative-direction
test that fails with the sanitizer unregistered) and an idempotency suite
(replay of a confirmed and of a failed checkout, key/payload mismatch, a
duplicate while the owning attempt is still in flight, six concurrent
requests on one key, the unchanged behaviour of an unkeyed request, amount
precision at both boundaries, and JSON-numeric replay equality).
Guard tests cover unset
defaults, loopback ranges, IPv4-mapped IPv6, wildcard rejection, and the
management-child import/address behavior.

## 9. Telemetry pipeline (Phase 3A) + visualization (Phase 3B-1)

The Java services run locally (see §5/§8b); only the collection
infrastructure runs in Docker. From `observability/`:

```powershell
docker compose up -d          # collector + Prometheus + Grafana (all pinned images)
docker compose logs -f otel-collector
docker compose down           # stop it
```

What it does: receives OTLP traces on :4317/:4318, prints spans to its own
log (debug exporter — the trace verification path), scrapes each service's
`/actuator/prometheus` (ports 8080–8084 via `host.docker.internal`), and
re-exposes the collected metrics Prometheus-compatible on :8889. Collector
health: `GET http://localhost:13133/`.

All seven published host ports are loopback-only:
`127.0.0.1:4317`, `:4318`, `:8889`, `:13133` (collector), `:3100` (Loki),
`:9090` (Prometheus), and `:3000` (Grafana). The container-internal receiver
bindings and container-to-container paths are unchanged, so Prometheus still
scrapes only the collector's `:8889`, the collector still scrapes the local
services through `host.docker.internal`, and Loki still receives OTLP at
`http://loki:3100/otlp`. Local UI/API access remains
`http://localhost:<port>`.

Phase 3B-1 adds, in the same Compose file: Prometheus on :9090 scrapes
only the collector's `:8889` (never the Java services directly — single
metrics path, no duplicates), and Grafana on :3000 reads Prometheus
through a provisioned datasource (local defaults, no secrets) with one
provisioned `Systivex Metrics` dashboard — a fresh `docker compose up -d`
reproduces both with no browser setup. Per-service identity in queries is
the `service` label (`prometheus.yml` maps the collector-kept
`server_port` to service names, because the collector stamps
`service_name="systivex"` on everything it scrapes).

Phase 3B-2 adds, in the same Compose file: Loki on :3100 (single binary,
filesystem storage in a Docker volume, no auth — local only, see
`loki-config.yml`) plus a provisioned Loki datasource in Grafana, so
Explore works with no browser setup and no new dashboard. The Java
services ship the same console records over OTLP/HTTP
(`management.logging.export.otlp.*`, on top of the unchanged console
pattern) through a new `logs` pipeline in the existing
`otel-collector.yml` (`otlp` receiver → `batch` → OTLP/HTTP export to
`http://loki:3100/otlp`; the exporter appends `/v1/logs` itself).
The bridge that makes records flow is per-service and small: the OTel
Logback appender (`logback-spring.xml` + `OtelLogAppenderInstaller`;
Boot does not install one itself — properties alone ship nothing).
In Loki, only `service.name` is an index label; trace/span IDs stay
searchable structured metadata (`{service_name="order-service"} |
traceId="<hex>"`), never stream labels — see `loki-config.yml` and
`DECISIONS.md` D21. Logs are evidence about runtime behavior, not
authoritative truth.

Per-service checks (services running):

```powershell
Invoke-RestMethod -Uri "http://localhost:8082/actuator/prometheus"  # raw exposition
```

Distributed-trace check: `POST /api/v1/checkout` (§8b), then find the single
trace ID spanning `gateway-service` / `order-service` /
`inventory-service` / `payment-service` in the collector log
(`http post /api/v1/checkout` server span plus `checkout`,
`inventory.reservation`, `payment.authorization` business spans share it).

Configuration: `management.opentelemetry.tracing.export.otlp.endpoint`
defaults to `http://localhost:4318/v1/traces` and is overridable via
`OTEL_TRACING_ENDPOINT` — never a secret. Sampling is 1.0, correct only for
local development volume. Telemetry endpoints bind locally with no auth;
do not expose them beyond the machine (see `THREAT_MODEL.md` §3a).

## 10. Twin synchronization (Phase 4)

The control plane can model the target environment in its own twin with
one explicit trigger (control plane running per §5, against your local
PostgreSQL — tests use Testcontainers instead):

```powershell
# Repository root resolves automatically (backend/target-services from here);
# override per machine with $env:SYSTIVEX_OBSERVATION_REPOSITORY_ROOT or per call:
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/sync" -Method Post `
  -ContentType "application/json" -Body '{}' | ConvertTo-Json
# -> {"entitiesCreated":15,...,"relationshipsCreated":18,...} (first run;
#    re-runs report created:0/unchanged:15+18 — idempotent)
```

Inspect the graph through the existing endpoints:

```powershell
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/entities" |
  Where-Object { $_.externalRef -like 'target-service:*' } |
  Select-Object type, name, externalRef
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/relationships" | Measure-Object | Select-Object Count
```

Notes and limits:

- The connector reads `application.example.properties`, controller route
  annotations, and Flyway migration SQL under the repository root. It never
  reads live `application.properties`, never touches the environment, and
  never writes to the repository — so no password or secret can flow into
  the twin. Scanned files are never executed.
- Only connector-owned rows (metadata `managedBy: repository-connector`)
  are created/updated. Manual rows are preserved; an identity collision
  fails the whole sync with 409 and rolls back (nothing partial).
- Bad roots fail with 400 before any write. The run is one transaction.
- Localhost-only: this control-plane endpoint relies on the control plane's
  loopback listener (the live root `application.properties` sets
  `server.address=127.0.0.1`) and `LoopbackGuard`, which refuses non-loopback
  peers with 403. The target-service guards do **not** protect this endpoint;
  they only bind the four target services. The control plane has no
  code-level binding guard analogous to the target services, so do not rely
  on the example template or a live file alone. Do not bind `0.0.0.0`
  without an authentication story and a recorded review. No watchers,
  schedulers, Git remotes, or telemetry
  ingestion — those are deferred by decision.

## 11. Change-impact analysis (Phase 5)

Read-only BFS over the synced twin graph (control plane running per §5,
twin synced per §10 — tests use Testcontainers instead):

```powershell
# Potentially affected components for a table change, with evidence paths:
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/impact?from=target-table:inventory_db.inventory_items" |
  Select-Object -ExpandProperty impacted | Select-Object type, externalRef, depth, viaStart
# -> inventory-service + inventory_db (depth 1), order-service, sibling tables,
#    inventory API (depth 2), gateway-service (depth 3), ... each with >= 1 path
#    in .paths recording the FORWARD/REVERSE direction of every step.

# Multiple starts (union), bounded depth, filtered output types:
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/impact?from=target-table:inventory_db.inventory_items&from=target-table:payment_db.payments&maxDepth=3&includeTypes=SERVICE"
```

Notes and limits:

- `from` accepts entity UUIDs or `external_ref` values, 1–10 per call;
  blank or oversized input fails 400 before any graph work; unknown
  identifiers fail 404. `maxDepth` defaults to 6 (bounded 1–10).
  `includeTypes` defaults to SERVICE, API, DATABASE, TABLE; filtered-out
  types are still traversed through, only omitted from the output.
- One `@Transactional(readOnly=true)` snapshot per call: entity and
  relationship counts are identical before and after every query (asserted
  in tests). No migration, no writes, no filesystem or network access.
- Traversal follows stored directions both ways and records each step:
  reverse CALLS/DEPENDS_ON/WRITES/CONTAINS/EXPOSES explain which components
  depend on the changed one ("may affect"); forward steps list downstream
  dependencies explicitly as reachability, never confirmed breakage.
  Relationship types without documented domain meaning (including manual
  rows, e.g. READS) are included as structural reachability with a generic
  explanation — no invented semantics.
- Over-approximation is by design: `WRITES` links a service to every table
  in its owned database (Phase 4 granularity), and no `READS` edges exist,
  so results are "potentially affected", not a blast-radius proof.
- Cycles: any revisit is cut so traversal terminates, but
  `cycleEncountered:true` is reported only for genuine directed cycles
  (one consistent traversal direction around the loop — directed 2-cycles
  over distinct relationships, self-loops, returns to a start via another
  edge). Bidirectional backtracks over the same relationship and
  undirected-only loops (diamonds, service—table—database triangles)
  terminate silently. Alternative paths
  to an already-reached node are still reported. Caps truncate explicitly:
  500 nodes (`truncationReason: node-cap`) / 2000 paths (`path-cap`).
- `snapshotObservedAt` is the observation timestamp of the call, not a
  graph revision. Same input over an unchanged graph returns identically
  ordered results (starts, adjacency, impacted, and paths are all sorted).

## 12. Runtime observation (Phase 6)

Pull-based health/counter annotation over the synced twin graph (control
plane running per §5, twin synced per §10, target services running for
live evidence — tests use fixtures instead):

```powershell
# Annotate matched target-service:* rows with validated runtime facts:
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/observations" -Method Post `
  -ContentType "application/json" -Body '{}' | ConvertTo-Json -Depth 10
# -> {"observedAt":"...","servicesProcessed":4,"factsUpdated":4,"factsUnchanged":0,...}
# Re-polling with identical counters reports factsUpdated:0 while observedAt advances.
```

Notes and limits:

- Ingests only the pinned contract: Actuator health status plus the six
  tag-free business counters (`checkout.success/failure`,
  `inventory.reservation.success/rejected`,
  `payment.authorization.success/declined`; gateway health only).
  Collection targets come from twin metadata on `127.0.0.1` — the request
  carries no URLs. No schedulers, watchers, bulk log import, or raw trace
  storage; trace/log presence is not collected (no privacy-safe source).
- Absent counter families stay absent (never zero-filled); unreachable
  services are recorded per-service as unavailable with limitations. A run
  where nothing was reachable returns zero updates plus explicit
  limitations — never a success claim.
- Validation is fail-closed before any write: unknown business families,
  labels on allowlisted counters, oversized/malformed payloads, and
  privacy-sensitive content abort the run (400/409) with full rollback.
  One transaction per run; only the namespaced `runtime` metadata key is
  written (manual rows, other keys, and all relationships untouched).
  Phase 4 re-syncs preserve `runtime`; Phase 5 impact semantics unchanged.
- Localhost-only like the sync trigger: the endpoint refuses non-loopback
  peers with 403. Do not expose it beyond the machine without the production
  identity and non-local serving review (control-plane JWT auth landed in
  Phase 10).

## 13. Change-risk assessment (Phase 7)

Read-only classification over the impact traversal plus runtime metadata
(control plane running per §5, twin synced per §10 and observed per §12 —
tests use Testcontainers instead):

```powershell
# Ordinal risk levels with reasons for a table change:
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/risk?from=target-table:inventory_db.inventory_items" |
  Select-Object -ExpandProperty risks | Select-Object externalRef, level, uncertain, stale
# -> depth-1 rows MEDIUM, deeper rows LOW on a fresh healthy graph; DOWN or
#    recorded failures raise toward HIGH; services without runtime UNKNOWN.
```

Notes and limits:

- Same `from` (1–10 UUID/external-ref), `maxDepth` (1–10, default 6),
  and `includeTypes` conventions as §11; blank/oversized input fails 400,
  unknown identifiers 404. One `@Transactional(readOnly=true)` unit: entity
  and relationship counts are identical before and after every query
  (asserted in tests). No migration, no writes, no new dependencies.
- Taxonomy `risk-v1` (see `RiskTaxonomy`): depth base, 5+ evidence-path
  fan-out, service health, cumulative failure counters (never rates, never
  incident proof; zero never lowers), 30-minute freshness (exactly 30m is
  fresh; older is stale with severe signals retained). Only services carry
  runtime, so only services receive runtime reasoning.
- Every entry carries sorted reasons plus `uncertain`/`stale` flags.
  Advisory only: potentially affected is not confirmed breakage, and the
  result never authorizes an action. Read-only GET at the same trust level
  as the impact endpoint; do not expose beyond the machine without auth.

## 14. Change simulation (Phase 8)

Hypothetical before/after comparison over the persisted twin graph plus
runtime metadata (control plane running per §5, twin synced per §10 and
observed per §12 — tests use Testcontainers instead):

```powershell
# What would change if inventory_items and its edges were gone?
$proposal = @{
  from = @("target-service:gateway-service")
  operations = @(
    @{ type = "REMOVE_ENTITY"; entity = "target-table:inventory_db.inventory_items" }
  )
} | ConvertTo-Json -Depth 10
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/simulations" -Method Post `
  -ContentType "application/json" -Body $proposal |
  Select-Object simulated, advisory,
    @{ n = "removed"; e = { $_.delta.impactedRemoved } },
    @{ n = "graph"; e = { $_.graph } }
# -> simulated True, advisory "SIMULATED — NOT EXECUTED",
#    removed lists inventory_items, graph shows one fewer entity and the
#    cascaded edges gone from the hypothetical counts.
```

Notes and limits:

- Same `from` (1–10 UUID/external-ref), `maxDepth` (1–10, default 6),
  and `includeTypes` conventions as §11, validated identically
  (blank/oversized → 400, unknown → 404). Operations are limited to
  `REMOVE_ENTITY` (entity plus all incident relationships disappear from
  the hypothetical graph only), `ADD_RELATIONSHIP`, and
  `REMOVE_RELATIONSHIP`. Fixed validation order: shape → 400,
  resolution → 404, proposal conflicts → 409 (analysis-root removal,
  duplicate/contradictory operations compared canonically so UUID and
  external-reference spellings collide, adding an existing edge,
  removing a missing edge, edges incident to a removed entity).
- Both scopes reuse the Phase 5 traversal and the Phase 7
  classification over identical roots and settings — no duplicated
  algorithms. The response pairs `before`/`after` impact+risk scopes
  with a deterministic `delta` (sorted added/removed refs, risk
  membership and level changes, uncertainty counts, truncation-changed
  flag), a baseline/hypothetical `graph` summary, and explicit
  `limitations` (truncation lines, uncertain-evidence lines, runtime
  reuse, caps). Runtime telemetry is reused unchanged; no runtime
  behaviour is simulated.
- One `@Transactional(readOnly=true)` unit: nothing is persisted — no
  proposals, entities, relationships, or runtime metadata (entity and
  relationship counts are identical before and after every simulation,
  asserted in tests). `simulated: true` and the `SIMULATED — NOT
  EXECUTED` advisory mark every response. No migration, no writes, no
  new dependencies. Same trust level as the impact/risk endpoints; do
  not expose beyond the machine without auth.

## 15. Advisory policy evaluation (Phase 9)

Deterministic ALLOW/REVIEW/DENY over the server-computed hypothetical
result (control plane running per §5, twin synced per §10 and observed
per §12 — tests use Testcontainers instead). The request body is the
exact Phase 8 proposal format; caller-supplied risk or deltas are never
accepted:

```powershell
# Advisory decision for removing inventory_items from the gateway scope:
$proposal = @{
  from = @("target-service:gateway-service")
  operations = @(
    @{ type = "REMOVE_ENTITY"; entity = "target-table:inventory_db.inventory_items" }
  )
} | ConvertTo-Json -Depth 10
Invoke-RestMethod -Uri "http://localhost:8080/api/v1/twin/policy-evaluations" -Method Post `
  -ContentType "application/json" -Body $proposal |
  Select-Object decision, policyVersion, @{ n = "rules"; e = { $_.rulesFired.code } }
# -> decision REVIEW or DENY with stable rule codes on this graph
#    (services without runtime read UNKNOWN); ALLOW only on a fresh,
#    healthy, untruncated graph with no increases.
```

Notes and limits:

- Same proposal validation as §14 (blank/oversized → 400, unknown →
  404, conflicts → 409) before any evaluation; rejected proposals yield
  no decision. The service re-runs the simulation server-side and
  evaluates the computed after-scope risks, delta, and truncation flags
  against the immutable `policy-v1` ruleset (see `PolicyTaxonomy`):
  HIGH remaining or either scope truncated → advisory DENY; increased,
  UNKNOWN, or uncertain/stale evidence → REVIEW; otherwise advisory
  ALLOW. Every fired rule is reported, sorted by code; final precedence
  is DENY > REVIEW > ALLOW.
- The response carries a bounded simulation summary (graph counts,
  delta, limitations — not full scopes), the taxonomy version, stable
  reason codes, and explicit non-authorization wording (`ADVISORY POLICY
  EVALUATION — NOT AN AUTHORIZATION; NOT EXECUTED`). ALLOW is still
  advisory and never an authorization grant; no approval, execution, or
  audit record is created.
- One `@Transactional(readOnly=true)` unit: nothing is persisted — no
  proposals, decisions, approvals, executions, or runtime metadata
  (entity and relationship counts are identical before and after every
  evaluation, asserted in tests). No migration, no writes, no new
  dependencies, no configurable policy surface. Same trust level as the
  intelligence endpoints; do not expose beyond the machine without auth.

## 16. Control-plane authentication (Phase 10)

The control plane is an OAuth2 JWT resource server (see `DECISIONS.md`
D28). Every `/api/v1/twin/*` call and `/actuator/prometheus` needs a
`Authorization: Bearer <JWT>` header from the configured trusted issuer:

| Endpoint | Required role |
|---|---|
| Twin/impact/risk GETs | `TWIN_READ` |
| Twin entity/relationship POSTs | `TWIN_ADMIN` |
| Simulations, policy-evaluations | `TWIN_ANALYZE` |
| Proposal drafts, assessment, submission, amendment | `TWIN_ANALYZE` |
| Proposal approve/reject (Phase 11 S5) | `TWIN_APPROVER` (never inherited from `TWIN_ADMIN`) |
| Sync, observations | `TWIN_OPERATOR` (+ loopback guard, still authoritative) |
| `GET /actuator/health` | anonymous (status only) |
| `GET /actuator/prometheus` | `TWIN_READ` |

`TWIN_ADMIN` inherits the other three operational roles, never
`TWIN_APPROVER`. Missing/invalid tokens get
401, valid tokens without the role get 403. Configuration
(`application.example.properties`, never committed with secrets):

```properties
systivex.security.jwt.enabled=true
systivex.security.jwt.issuer-uri=${SYSTIVEX_ISSUER_URI:}
systivex.security.jwt.jwk-set-uri=${SYSTIVEX_JWK_SET_URI:}
systivex.security.jwt.accepted-audience=systivex
systivex.security.jwt.role-claim=roles
systivex.security.jwt.clock-skew-seconds=60
systivex.security.jwt.allowed-roles=TWIN_READ,TWIN_ANALYZE,TWIN_OPERATOR,TWIN_ADMIN,TWIN_APPROVER
```

Set `$env:SYSTIVEX_ISSUER_URI="https://<trusted-issuer>"` before
starting; without it the application fails fast instead of serving an
unauthenticated API, and `enabled=false` is rejected. Automated tests use
locally generated signing keys (`security/TestJwt.java`). The
local Keycloak development setup has been used for manual local token
validation, but it is not production identity configuration and the console
does not implement live OIDC login. The four target-service APIs are unchanged
(open local-only endpoints).


### Authenticated manual workflow: sync → impact → risk → simulation → policy

This walkthrough uses the existing local control plane from §5 and the authentication
configuration from this section. Obtain a JWT from the **already configured trusted
issuer** out of band; Systivex does not provide a login endpoint or bundled identity
provider. Replace the placeholder below with a valid token in your local PowerShell
session. Never commit a real token or put it in a script, URL, screenshot, or log.

~~~powershell
$token = "<JWT from your trusted issuer>"
$headers = @{ Authorization = "Bearer $token" }
$baseUrl = "http://localhost:8080"
~~~

Every request below sends the Authorization: Bearer <token> header. The token must
be valid for the configured issuer and accepted audience. Role checks use the
application's role mapping and security rules (`JwtGrantedAuthoritiesConverter.java`
and `SecurityConfig.java`): **TWIN_ADMIN inherits TWIN_READ, TWIN_ANALYZE, and
TWIN_OPERATOR**. Therefore, a trusted token with `TWIN_ADMIN` can satisfy checks for
those three roles. **TWIN_APPROVER is explicit-only**: `TWIN_ADMIN` does not inherit
it, so a token must be granted `TWIN_APPROVER` to pass an approver-only check.
Missing/invalid tokens return **401**; a valid token without the required role (after
role inheritance is applied) returns **403**.

#### 1. Synchronize the local twin — TWIN_OPERATOR plus loopback guard

Run the application locally and ensure the sync request reaches it over loopback
(for example, keep the documented SERVER_ADDRESS=127.0.0.1 setting). The loopback
guard remains enforced even when the token has TWIN_OPERATOR.

~~~powershell
$syncParams = @{
  Uri = "$baseUrl/api/v1/twin/sync"
  Method = "Post"
  Headers = $headers
  ContentType = "application/json"
  Body = "{}"
}
Invoke-RestMethod @syncParams | ConvertTo-Json -Depth 10
~~~

The first sync may create the connector-owned entities and relationships; repeating
the request should be idempotent. See §10 for ownership and failure semantics.

#### 2. Inspect change impact — TWIN_READ

~~~powershell
$root = "target-table:inventory_db.inventory_items"
$impactUri = "$baseUrl/api/v1/twin/impact?from=$([uri]::EscapeDataString($root))"
$impact = Invoke-RestMethod -Uri $impactUri -Headers $headers
$impact | Select-Object -ExpandProperty impacted |
  Select-Object type, externalRef, depth, viaStart
~~~

The from value may be an entity UUID or external reference. The result describes
potentially affected components and evidence paths; it is not proof of breakage.
See §11 for depth, filtering, bounds, and limitations.

#### 3. Assess change risk — TWIN_READ

~~~powershell
$riskUri = "$baseUrl/api/v1/twin/risk?from=$([uri]::EscapeDataString($root))"
$risk = Invoke-RestMethod -Uri $riskUri -Headers $headers
$risk | ConvertTo-Json -Depth 10
~~~

Risk is an ordinal, advisory assessment based on impact and available runtime
evidence. Inspect each risk entry's `uncertain` and `stale` flags rather than
treating a risk level as authorization. The risk response does not expose truncation
or `limitations` fields; consult the impact or simulation response for related
bounded-result details where applicable. See §13.

#### 4. Simulate a hypothetical change — TWIN_ANALYZE

This example hypothetically removes the inventory-items table from the twin graph.
It does not remove a real database table or execute a change.

~~~powershell
$proposal = @{
  from = @("target-service:gateway-service")
  operations = @(
    @{ type = "REMOVE_ENTITY"; entity = $root }
  )
} | ConvertTo-Json -Depth 10

$simulationParams = @{
  Uri = "$baseUrl/api/v1/twin/simulations"
  Method = "Post"
  Headers = $headers
  ContentType = "application/json"
  Body = $proposal
}
$simulation = Invoke-RestMethod @simulationParams
$simulation | Select-Object simulated, advisory, delta, graph, limitations |
  ConvertTo-Json -Depth 10
~~~

Confirm that simulated is true and the advisory says SIMULATED — NOT EXECUTED.
The simulation is hypothetical and non-persistent. See §14 for supported operations
and validation behaviour.

#### 5. Evaluate the hypothetical change against policy — TWIN_ANALYZE

Use the same proposal format. The server recomputes the simulation and policy result;
do not submit caller-computed risk or deltas.

~~~powershell
$policyParams = @{
  Uri = "$baseUrl/api/v1/twin/policy-evaluations"
  Method = "Post"
  Headers = $headers
  ContentType = "application/json"
  Body = $proposal
}
$policy = Invoke-RestMethod @policyParams
$policy | Select-Object decision, policyVersion, rulesFired,
  @{ Name = "limitations"; Expression = { $_.simulation.limitations } },
  advisory |
  ConvertTo-Json -Depth 10
~~~

The result is advisory and must retain the wording
ADVISORY POLICY EVALUATION — NOT AN AUTHORIZATION; NOT EXECUTED.
Even ALLOW is not permission to perform a change. This endpoint creates no
approval, execution, or audit record. See §15 for policy precedence and rules.

**Security and scope:** never disable JWT validation to make a request succeed, invent
an issuer or role claim, or share the token. Keep the control plane local. If a call
returns 401, verify the token, issuer, audience, and expiry; if it returns 403, verify
the role granted by the trusted issuer. Do not weaken the loopback guard for sync.

## 17. Governed change proposals (Phase 11 — S1–S6 implemented)

Design agreed in `DECISIONS.md` D29; slices S1–S5 implemented with
green tests (see `PROJECT_STATUS.md`): immutable proposal
revisions addressed by `proposal_key` plus `revision_number`, with the
JPA optimistic-locking column kept separate and never exposed, under
`/api/v1/twin/proposals` (propose/assess/submit/amend with `TWIN_ANALYZE`,
approve/reject with a distinct `TWIN_APPROVER` that `TWIN_ADMIN` does
not inherit, reads and audit verification with `TWIN_READ`);
server-recomputed assessment binding with SHA-256 operation and
fingerprint hashes; policy `DENY` never approvable; 7-day default TTL
with 30-day maximum and lazy expiry (no scheduler); mandatory reasons;
hard `(issuer, subject)` separation of duties; a hash-chained audit log
that is tamper-evident, not tamper-proof; every mutation transactional
with its audit event; no execution endpoints.

## 18. Operator console (Phase 13 S1–S5 merged; S5 local live verification passed 2026-11-03; local development only)

`frontend/` is a React + Vite + **JavaScript** (no TypeScript) operator
console. Phase 13 S1, authorized by `DECISIONS.md` D33 and merged via PR #8,
provides the System Twin explorer over the existing `TWIN_READ` GET endpoints
`GET /api/v1/twin/entities[/{id}]` and
`GET /api/v1/twin/relationships[/{id}]`. Phase 13 S2, merged via PR #12 on
2026-10-29 (merge commit `62656c7a2f7ed547ac1262ae9e8a1d46e20dc7b4`), adds the
live-only **Impact & Risk** view over the existing
`GET /api/v1/twin/impact` and `GET /api/v1/twin/risk` endpoints. Phase 13 S3,
merged via PR #14 on 2026-10-29 (merge commit
`fef38681992f024ec0ccb2503e4167c9fd5e276c`), adds the live-only **Audit
Integrity** view over the existing `GET /api/v1/twin/audit/verify` endpoint.
Phase 13 S4, merged via PR #18 on 2026-11-02 under `DECISIONS.md` D36, adds the
live-only, read-only **Proposals** view over five `TWIN_READ` GET endpoints.
Phase 13 S5, implemented under D37 and merged via PR #20 on 2026-11-03 (merge
commit `10472f26a54fa488705fe5fbcdaf10bd18fed3cc`), adds the live-only
**Simulation & Policy** view over only `POST /api/v1/twin/simulations` and
`POST /api/v1/twin/policy-evaluations` with `TWIN_ANALYZE`. Its local live
verification passed on 2026-11-03 using standalone local-development Keycloak
26.8.1 at `http://127.0.0.1:8180/realms/systivex-dev`, the backend on
`127.0.0.1:8090` (health `UP`), and the Vite console on
`http://127.0.0.1:5173`. The **20/20 backend checks** verified no-token
**401**; `TWIN_READ`-only **403** for both POSTs; a `TWIN_ANALYZE` simulation
**200** with `simulated: true` and an unchanged baseline (14 impacted
before/after, 15 entities, 18 relationships, no delta); and an independent
policy **200** with decision **`REVIEW`**, version **`policy-v1`**, the exact
advisory, a bounded simulation summary, and one fired rule. Persistence
remained unchanged at **15 entities, 18 relationships, 1 proposal** after
simulation, policy evaluation, and UI interaction. A headless browser smoke
passed the token gate, access confirmation, simulation, and policy workflows
and found no bearer token in browser storage, the URL, or the DOM. These are
local live checks, not automated tests or CI. D34 remains the binding
local-development identity setup; this is not production identity or hosting.
The console performs no sync, observation, twin write, proposal mutation,
approval, execution, audit append, or audit repair. The two S5 POSTs are
advisory and non-persistent. The console adds no backend endpoint, CORS rule,
or hosting.

### Phase 14 S2 Slice 4 candidate preview (D48; merged via PR #55 on 2026-11-26)

The D48-authorized, fixture-only **candidate presentation** is a
development-only preview in `frontend/src/preview/syntheticCandidates.js` and
`frontend/src/views/CandidatePresentation.jsx`. It is reachable only when
`canUsePreview(import.meta.env)` is true (`DEV === true && PROD !== true`); the
fixture and view modules load through a DEV-only dynamic import and are excluded
from production builds. All candidate and evidence data is locally defined and
synthetic: no bearer token, backend request, Slice 3 invocation, provider use,
persistence, URL mutation, or network access is involved. A persistent
synthetic-data banner, a non-entailment notice, and per-candidate/evidence
synthetic labels are always visible. Only illustrative S-A/S-B states are
represented; S-C human review and S-D acceptance/rejection are not
representable, and there are no approval, rejection, execution, or other
candidate-decision controls. Keyboard focus moves to the presentation heading
on entry and returns to the preview button on exit. No production hosting or
live evidence is implied.

Prerequisites: **Node.js 24 LTS** (`frontend/.nvmrc`; `engines` requires
`>=24`). The backend must be running locally (`§5`; `127.0.0.1:8080` by default,
or `8090` with this machine's protected local configuration) for the console to
fetch data. Every command runs from `frontend/`:

```powershell
cd frontend
npm ci            # reproducible install from package-lock.json
npm test          # Vitest + Testing Library (303 tests across 29 files, PR #55 merge baseline; includes 58 focused S5/409)
npm run build     # production bundle in frontend/dist/
npm run dev       # Vite dev server at http://127.0.0.1:5173
```

The Vite dev server binds to `127.0.0.1` (`strictPort`) and proxies browser
calls to `/api` through to `http://127.0.0.1:8080` by default, so no backend
CORS rule is needed and the API is same-origin during development.
`SYSTIVEX_BACKEND_PORT` may select a different numeric loopback port; the
protected local backend configuration on this machine sets `server.port=8090`,
so run the console with `SYSTIVEX_BACKEND_PORT=8090` to proxy to it. The host,
scheme, and `/api` path remain fixed. Open the console, paste a bearer token
you already hold (the control plane still requires a valid JWT; S1–S4 reads need
`TWIN_READ`, while S5 needs `TWIN_ANALYZE`, `§16`), and browse entities,
relationships, the dependency graph, Impact & Risk, Audit Integrity, Proposals,
and Simulation & Policy.

The verified local live setup used three loopback services:

- Keycloak on `http://127.0.0.1:8180` (realm `systivex-dev`; issuer
  `http://127.0.0.1:8180/realms/systivex-dev`).
- Backend on `http://127.0.0.1:8090` (health `UP`).
- Vite console on `http://127.0.0.1:5173`.

This is a local-development Keycloak setup, not production identity
configuration or hosting.

Token handling: the token is held in memory for the tab only, cleared on
reload, and never written to `localStorage`, `sessionStorage`, `IndexedDB`,
cookies, a URL, or logs. There is **no login flow and no bundled identity
provider** — the trusted production issuer/client details remain unavailable,
so live OIDC sign-in is not implemented and is not claimed. Functional CI
(`.github/workflows/frontend-ci.yml`, D46) installs from the lockfile, runs the
test suite, and builds the bundle on Node 24 on every PR and every push to
`main`. Dependency auditing runs as a separate independent job when
`frontend/package.json` or `frontend/package-lock.json` changes, and on the
daily schedule or manual dispatch; that job may report "Not applicable —
frontend dependency manifests unchanged." without claiming a clean audit. The
high-severity audit threshold and dependency policy are unchanged. Do not add
production/static hosting or shared serving without a separately reviewed
decision (D33).

### Impact & Risk view (Phase 13 S2)

- Select one root entity from the already-loaded S1 snapshot. Selection itself
  sends no request. Choose **Analyze impact and risk** to issue exactly two
  GETs: `/api/v1/twin/impact?from=<UUID>` and
  `/api/v1/twin/risk?from=<UUID>`. No other query parameters are sent.
- S2 does not expose analysis-depth (`maxDepth`), impact type-filter
  (`includeTypes`), or multi-root controls. The root picker retains the existing
  S1 entity TypeFilter for choosing the analysis root. Backend defaults apply:
  `maxDepth=6` (allowed 1–10) and reported types
  `SERVICE,API,DATABASE,TABLE`; traversal still passes through other types.
  Impact caps are 500 nodes and 2,000 paths. Starts are not counted as
  impacted, and every impacted entity has at least one evidence path.
- Both responses are required: a failure shows one safe error and no partial
  result. Retry repeats both reads.
- Impact results show entity type/name/external ref, depth, `viaStart`, ordered
  `FORWARD`/`REVERSE` evidence steps with explanations, `entityCount`,
  `relationshipCount`, `nodeCount`, `pathCount`, `maxDepth`, `truncated`,
  `truncationReason`, `cycleEncountered`, `limits`, and the advisory note.
  "No truncation reported" does not imply completeness.
- Risk results show the backend severity order, level, reasons,
  `uncertain`/`stale`, taxonomy version, counts, and advisory note. The risk
  response has **no truncation or cycle fields**, so the view cannot verify
  risk completeness or risk traversal truncation. Do not infer or fabricate
  either.
- Impact and risk `snapshotObservedAt` values are separate computation times
  from separate calls; the UI labels them separately. Neither is a snapshot
  sync time or a general "last updated" time.

### Audit Integrity view (Phase 13 S3)

- The **Audit Integrity** item is live-only and is not present in the synthetic
  preview; preview mode remains the S1 explorer.
- Choose **Verify audit chain** to issue exactly one
  `GET /api/v1/twin/audit/verify` request (`TWIN_READ`). Nothing is requested
  until you act, and no other audit path is called.
- The view shows `status` (`OK`/`BROKEN`), `eventCount`, `headSeq`,
  `brokenAtSeq` (nullable; "Not reported" when null), and the bounded `detail`.
  `BROKEN` is a verification finding returned as HTTP 200, not a transport
  error. The view states that verification never repairs or changes the chain.
- The response is strictly validated; malformed bodies produce a fixed safe
  error. Retry repeats only the verification GET.
- There is no audit append, repair, proposal mutation, approval, or execution
  control. The view shows the chain state, not proposal contents. Phase 13 S4
  later added read-only proposal/revision/audit-event browsing in the separate
  **Proposals** view; S3 remains the only chain-verification surface.

### Local verification and smoke procedure

The S2 checkpoint recorded 20 focused tests and 110 total frontend tests
passing, a successful production build, and zero high-severity audit findings.
The S3 checkpoint recorded 13 focused `AuditIntegrity` tests and 144 total
frontend tests across 18 files, a successful production build, zero
high-severity audit findings, and a clean `git diff --check`.
A Phase 13 S2 headless-Chrome smoke test against local Keycloak and the backend
passed **41/41 checks** using the real local twin: 15 entities, 18 relationships,
14 impacted entities, 24 evidence paths, and 14 risk entries. That run verified
the two GETs, root selection without requests, explicit Analyze, evidence
keyboard controls, root-change clearing, preview exclusion, token
storage/network checks, reload clearing, 401 handling, retry, and recovery with
a fresh valid token. The rejected-token case used an **invalid-signature
token**, not a naturally expired token. S3 was verified by its automated suite
and production build (PR #14); no separate S3 browser smoke run was recorded.
S4's authenticated live smoke on 2026-11-02 loaded the first proposal page
successfully, but the database contained zero proposals, so proposal detail,
revision history, selected historical revision, and per-proposal audit evidence
were not live-exercised; those workflows are covered by the automated test suite.

Phase 13 S5's local live verification on 2026-11-03 passed **20/20 backend
checks** and a headless browser smoke against standalone local Keycloak 26.8.1
on `127.0.0.1:8180`, the backend on `127.0.0.1:8090`, and Vite on
`127.0.0.1:5173`. The backend checks covered no-token **401**, `TWIN_READ`-only
**403** on both POSTs, a `TWIN_ANALYZE` baseline simulation **200**
(`simulated: true`, unchanged baseline: 14 impacted before/after, 15 entities,
18 relationships, no delta), and an independent policy **200** (`REVIEW`,
`policy-v1`). Persistence stayed at **15 entities, 18 relationships, 1
proposal**. The headless smoke passed the token gate, access confirmation,
simulation, and policy workflows and found no token in browser storage, the
URL, or the DOM.

To repeat the smoke locally:

1. Start PostgreSQL, the backend (`§5`), and the local Keycloak development
   setup if using it. Obtain a valid `TWIN_READ` bearer token out of band.
   Never put a real token in a script, URL, screenshot, log, or repository.
2. From `frontend/`, run `npm ci`, `npm test`, `npm run build`, then
   `npm run dev`. Open `http://127.0.0.1:5173`.
3. Paste the token, load the twin, open **Impact & Risk**, select one root, and
   choose Analyze. In browser devtools, confirm exactly the two illustrated GET
   requests with one `from` UUID each and HTTP 200.
4. Check impacted/evidence fields, both response timestamps, risk flags and
   ordering, the risk-completeness caveat, root-change clearing, and that the
   token is not present in storage, the URL, the DOM, or logs.
5. Open **Audit Integrity**, choose **Verify audit chain**, and confirm exactly
   one `GET /api/v1/twin/audit/verify` request with HTTP 200. Check the
   `OK`/`BROKEN` status, event/head counts, nullable `brokenAtSeq` handling, the
   diagnostic detail, and that the token is still absent from storage, the URL,
   the DOM, and logs. Confirm the Audit Integrity item is absent in preview mode.
6. For S5, use an identity with `TWIN_ANALYZE` and confirm unauthenticated POSTs
   return 401 while a `TWIN_READ`-only identity returns 403 on both POSTs. Run
   a baseline simulation and an independent policy evaluation; expect 200,
   `simulated: true`, policy `REVIEW`/`policy-v1`, and unchanged counts (15
   entities, 18 relationships, 1 proposal). Repeat in the headless browser and
   confirm the token remains absent from storage, the URL, and the DOM.

Live OIDC login was not implemented or tested; the local Keycloak development
setup is a local verification setup, not production identity configuration. The
optional `observability/` telemetry collector is not required by the console.
If it is not running, the backend may emit non-fatal OTLP export warnings.

S1 is merged in PR #8, S2 in PR #12, S3 in PR #14, S4 in PR #18, and S5 in
PR #20; S5 passed local live verification on 2026-11-03. The frontend remains
local-development-only and is not production hosted or live-OIDC-integrated.
Proposal/revision/audit-event browsing is implemented read-only in S4
(PR #18), and the Simulation & Policy advisory UI is implemented, merged, and
local live-verified in S5 (PR #20).

## 19. Deterministic evidence packets (Phase 14 S1, D39)

The internal `evidence` package (`backend/src/main/java/com/soubhagya/systivex/evidence/`)
assembles transient, read-only evidence packets from existing domain services.
It has no controller, endpoint, persistence, or caller-identity input.

Organization:

- `EvidencePacketAssembler` — the single orchestration service. It reads the
  bounded graph snapshot (`TwinService.readGraphSnapshot()`), resolves roots
  against that snapshot only, and dispatches by the single validated
  `EvidenceMode` in `EvidencePacketRequest`: `BASELINE` (resolved impact +
  risk), `SIMULATION` (`simulateResolved` only), or `POLICY_EVALUATION`
  (`simulateResolved`, then `evaluateResolved` — never the unbounded
  `evaluate(SimulationRequest)` path). It enforces packet-wide limits
  (100 items per source family, 1,000 total, 262,144 serialized UTF-8 bytes)
  and fails with typed `EvidenceAssemblyException` (`PACKET_TOO_LARGE`) rather
  than truncating JSON.
- Nine source adapters implement `EvidenceSource<T>` (one per family: twin
  entity, twin relationship, runtime observation, impact, risk, simulation,
  policy, proposal revision, audit events) and map already-loaded source
  data into immutable `EvidenceItem` records using strict allowlists.
- Model records: `EvidencePacket` (packet-local `P<n>` ref, mode, items,
  limits, omissions), `EvidenceItem` (`E<n>` ref, category, source, scope,
  version, timestamps, content, limitations, qualification, status, counts),
  `EvidenceReference`, `EvidenceOmission`, `EvidenceTimestamp`,
  `EvidenceLimits`, and the per-family payload records.

Verification (from `backend/`, JDK 21):

```powershell
./mvnw clean compile -DskipTests
./mvnw test "-Dtest=EvidenceModelTest,EvidencePacketAssemblerTest,EvidenceSourceContractTest,IntelligenceEvidenceAdapterTest,ProposalAuditEvidenceAdapterTest,RuntimeObservationEvidenceAdapterTest,SimulationPolicyEvidenceAdapterTest,TwinEvidenceAdapterTest"
./mvnw test
```

Expected: focused evidence suite 95 tests and full suite 505 tests, 0
failures (Docker required for Testcontainers tests). The assembler performs
no writes and supplies evidence only — no claims, narratives, approvals, or
execution.

## 20. Claim contract and deterministic validator (Phase 14 S2 Slice 1, D40)

D40 authorizes Slice 1 implementation only: provider-independent immutable
claim records plus a deterministic validator over in-process S1 packets.

Authorized scope:

- Claim structures: statement, D38 category, packet-local `E<n>` references,
  qualification, limitations, packet reference, and mode. No confidence
  scores, recommendations, authorizations, or execution semantics.
- Validator responsibilities: schema/bounds checks; packet identity;
  reference existence (unknown/foreign references rejected); category
  consistency; qualification/status propagation (exhaustive 32-pair table,
  `UNCERTAIN` floor for `UNAVAILABLE`, explicit precedence — never enum
  order); limitation inheritance; mode-aware insufficiency (9-family ×
  3-mode matrix — only applicable-family omissions block a category);
  deterministic wording screen (causality, breakage, safety, completeness,
  authorization, execution assertions rejected).
- Packet provenance: only the in-process `EvidencePacket` produced by
  `EvidencePacketAssembler` in the same JVM; never caller-deserialized
  JSON or externally supplied packets.
- Required tests: full 32-pair propagation table including invalid-pair
  rejection; mode matrix (27 cells); insufficiency; limitation
  inheritance; wording screen; adversarial fixtures (fabricated/foreign
  references, category laundering, policy `ALLOW` misuse, audit→chain
  verification, hypothetical-as-executed).

Explicit prohibitions: no Spring AI or provider dependency, no Ollama
integration, no model invocation, no prompt construction, no generated
claims or narratives, no public endpoints, no persistence, no new roles.
Slice 2 (Spring AI + local Ollama per D8) was separately authorized and
implemented under D41 via PR #27; Slice 3 (generation + evaluation)
remains separately gated. Provenance validation never proves semantic
entailment; human review remains authoritative.

## 21. Local model provider integration (Phase 14 S2 Slice 2, D41)

D41 (adopted 2026-11-09) adopted the Slice 2 design; implementation was
separately authorized and completed under PR #27 (merge commit
`c6ae7265339c2aeebec58db0f0b22be79dcf2e09`). The design and
implementation criteria below are now satisfied and verified: 63/63 focused
tests and 622/622 full backend tests passed. Slice 3 remains separately
gated. D41 remains the governing adopted decision.

- Provider-neutral internal inference boundary on direct
  `spring-ai-ollama:2.0.2` (no starter); manual `OllamaApi`/`OllamaChatModel`
  construction; `@ConditionalOnProperty(name = "ai.local.enabled", ...,
  matchIfMissing = false)`. Verified minimal boundary: framework 7.0.9
  (Boot 4.1.1 BOM), jackson 3.1.5; no ChatClient/memory/tool/embedding/
  RAG/vector/MCP artifacts.
- Bounded synchronous inference only: 65,536-byte cap enforced during
  streaming read, no byte 65,537 to caller/parser; single counter share
  across single-byte/bulk reads; override `skip` (no `FilterInputStream`
  bypass); `Content-Length` checked pre-stream but never relied on alone;
  bounded 1-byte lookahead distinguishes exact-limit EOF from oversized
  chunked bodies. Mandatory tests additionally include chunked-unknown-length,
  missing/misleading Content-Length, declared-over-limit, `transferTo()`,
  plus exact/overflow read, `readAllBytes`, close, and I/O failure cases.
- No-retry inference: wire `OllamaChatModel.Builder.retryTemplate(
  RetryTemplate)` with `new RetryTemplate(RetryPolicy.builder().
  maxRetries(0).build())` (runtime-proven: 1 total attempt); keep inference
  `RetryPolicy` distinct from `ModelManagementOptions` pull behavior; never
  introduce `org.springframework.retry:spring-retry`
  (`RetryTemplate.builder().maxAttempts(int)`).
- Network isolation: exact direct-only `ProxySelector` instance
  (`Proxy.NO_PROXY`, never `ProxySelector.getDefault()`) through
  `HttpClient` → `JdkClientHttpRequestFactory` → bounded wrapper →
  `RestClient.Builder.requestFactory(...)` →
  `OllamaApi.Builder.restClientBuilder(...)`; `followRedirects(
  HttpClient.Redirect.NEVER)` (the JDK method name); no fallback HTTP
  client; `webClientBuilder` explicitly set though never used; connect
  timeout via `HttpClient.Builder.connectTimeout(...)`, read via
  `JdkClientHttpRequestFactory.setReadTimeout(...)`. Tests: proxy-bypass,
  302/307 redirect rejection, transport identity, outbound-path proof.
  Deployment: Ollama shares the application's loopback/network namespace
  (no Docker bridge / `host.docker.internal` substitute).
- Model identity: installed-model digest via `/api/tags` + `/api/show`
  (2.0.2 `OllamaApi` has no `/api/ps` method); no per-request
  cryptographic identity proof is claimed. Corrected Spring 7 APIs
  (`getStatusCode(): HttpStatusCode`, `getStatusText()`) are mandatory.
- Slice 2 excludes prompts, generated claims, endpoints, persistence,
  tools/RAG/memory, and cloud fallback. Agent remains untrusted and
  authority-less; no execution/mutation/authorization capability is
  introduced by D41.
