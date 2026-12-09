# Telemetry transaction flow

> **Current implementation — post-refactor (issue #64)**
>
> This document describes the telemetry observation flow **as implemented
> after issue [#64](https://github.com/soubhagya-behera/Systivex/issues/64)**
> ("keep telemetry HTTP collection outside the JPA write transaction"),
> delivered in PR #78. HTTP collection and payload validation now happen
> entirely outside any database transaction; persistence happens in one
> short, separately-managed write transaction. The governing product
> decision for the behaviour documented here is D24 in
> [`DECISIONS.md`](../DECISIONS.md); the phase summary lives in
> [`ARCHITECTURE.md`](../ARCHITECTURE.md).
>
> All source references below are `path:line` against the current
> (`feat/issue-64-telemetry-transaction-refactor`) checkout. If production
> code moves, this document and its references should be updated in the
> same change.

## 1. The flow at a glance

An operator explicitly triggers one observation run:

- `POST /api/v1/twin/observations` with an empty (or absent) body
  (`ObservationController.java:37-39`); there is no scheduler, poller, or
  watcher (`ObservationController.java:11-21`).
- The controller first applies the loopback guard and refuses non-loopback
  callers (`ObservationController.java:40-45`).
- It then calls `TelemetryObservationService.observe()`
  (`ObservationController.java:46`).

`observe()` is **not** annotated `@Transactional`
(`TelemetryObservationService.java:69`). One run proceeds in two phases:

1. **Collection phase (no transaction).** Capture one run timestamp
   (`TelemetryObservationService.java:70`); load the connector-managed
   services (`:71`, `:128-135`); validate identity and ports for every
   managed service (`:77`); freeze immutable captured identities
   (`:82-87`); then collect and validate raw snapshots for all services
   (`:88`). The blocking HTTP calls happen here, with no database write
   transaction open (`collectAll()`, `:177-185`).
2. **Write phase (one short transaction).** Hand the captured identities
   and validated facts to `TelemetryFactWriter.write(...)` (`:93`), which
   locks, revalidates, and saves all rows atomically (§2.6). The
   `ObservationReceipt` is built only after that call returns
   (`:95-125`); if the write transaction fails, no receipt is returned
   and nothing is partially persisted.

If no managed services exist, the run fails fast with
`EntityNotFoundException` advising the caller to synchronize the twin
first (`TelemetryObservationService.java:72-76`), before any collection.

## 2. `TelemetryObservationService` step by step

### 2.1 `managedServices()` — which rows are observed

`managedServices()` (`TelemetryObservationService.java:128-135`) loads
**all** entities with `entities.findAll()` (`:129`) and keeps those that:

- are of type `SERVICE` (`:130`);
- have a non-null `externalRef` starting with `target-service:` (`:131`);
- are connector-owned, i.e. `metadata.managedBy` equals
  `repository-connector` (`:132`, `isConnectorOwned` at `:137-140`).

The result is sorted by `externalRef` (`:133`), so collection order is
deterministic. Manual rows and rows owned by anyone else are never
selected — and therefore never modified by telemetry. Each repository
call runs in its own short read transaction, which has committed before
collection begins; the returned `SystemEntity` instances are detached
read snapshots used only for identity capture and snapshot validation.

### 2.2 `validateIdentity()` / `toPort()` — identity and port validation

`validateIdentity()` (`TelemetryObservationService.java:142-161`) runs for
**every** managed service before any HTTP call is made (`:77` precedes
`:88`):

- The short name is the `externalRef` with the `target-service:` prefix
  stripped (`:145`). It must be a key of `AllowedCounters.SERVICE_FAMILIES`
  (`:146`); an unknown mapping aborts the run with
  `OwnershipConflictException` (`:147-149`).
- The port is read from twin metadata (`metadata.port`, `:151`) and
  converted by `toPort()` (`:163-175`): a `Number` contributes its
  `intValue()` (`:164-166`), a `String` is trimmed and parsed
  (`:167-173`), and anything else — including unparseable text — yields
  `-1`.
- A converted value outside `1..65535` aborts the run with
  `OwnershipConflictException` (`:153-157`).

Validated ports are kept in a `LinkedHashMap` keyed by entity
(`:143,158`), preserving the sorted managed-service order for collection.

### 2.3 Captured identities — frozen before collection

Immediately after validation and **before** any HTTP request, each
managed service's identity is frozen into an immutable
`CapturedServiceIdentity` (`TelemetryObservationService.java:82-87`).
The record (`CapturedServiceIdentity.java:19-24`) carries the entity
`id` (UUID), `externalRef`, `SystemEntityType`, the `managedBy`
ownership marker, and the already-validated collection `port`; the
`from(entity, port)` factory (`CapturedServiceIdentity.java:30-39`)
reads the marker from the entity metadata. Mutable `SystemEntity`
instances are never passed to the writer as identity snapshots: if a row
is deleted, recreated, re-owned, or re-ported while HTTP collection is
in flight, the writer detects the mismatch after taking its locks (§2.6)
and the whole write rolls back.

### 2.4 `collectAll()` — blocking HTTP outside any transaction

`collectAll()` (`TelemetryObservationService.java:177-185`) iterates the
managed services in order and, for each one, calls `source.fetch(port)`
(`:181`) and immediately validates the returned snapshot (`:182`). These
are blocking loopback HTTP calls, and they now happen **outside** any
database transaction: no transaction is open during collection, and no
write happens before collection and validation of every service have
completed.

### 2.5 `validateSnapshot()` — transport failure vs. invalid payload

`validateSnapshot()` (`TelemetryObservationService.java:187-239`) treats
the two legs differently, and that distinction is the core of D24's
availability-vs-validity rule:

- **Health leg — failure is a limitation, not an abort.** If the snapshot
  or its health body is present, `HealthParser.parse(...)` runs
  (`:195-198`). An `IllegalArgumentException` from the parser is caught
  and recorded as a `"health unavailable (...)"` limitation
  (`:199-201`). A missing health body records
  `"health unavailable (no response from service)"` (`:203`).
- **Metrics leg — failure aborts the whole run.** If a metrics body is
  present, `PrometheusCounterParser.parse(...)` runs (`:211`) and its
  `IllegalArgumentException` is deliberately **not** caught here: a
  reachable-but-invalid or privacy-sensitive payload aborts the entire
  run before any write. Parsed counters are then filtered to the
  families expected for that specific service (`:212-215`), so one
  service's counters are never attributed to another.
- **Absent families are limitations, never zeroes.** Every expected
  family missing from the parsed counters adds a
  `"counter ... not exposed by service; no value inferred"` limitation
  (`:217-220`). When the metrics leg is missing entirely, the unavailable
  limitation is recorded plus one such limitation per expected family
  (`:222-228`).
- **Gateway is health-only.** A service whose expected set is empty adds
  `"no business counters defined for this service; health only"`
  (`:230-232`).

The result is an `ObservedServiceFacts` carrying the external ref, the
re-derived port, health status/availability, the filtered counters, and
the limitations (`:232-238`).

### 2.6 `TelemetryFactWriter` — the single transactional write path

`TelemetryFactWriter` (`TelemetryFactWriter.java:33-34`) is a separate
Spring bean whose public `write(...)` method is `@Transactional`
(`TelemetryFactWriter.java:52-56`). `TelemetryObservationService` holds
it by constructor injection (`TelemetryObservationService.java:50-59`)
and calls it across the bean boundary (`:93`), so the transaction is
honoured by the Spring proxy — never by self-invocation. The method
executes in phases:

1. **Match check.** Facts and identities must cover exactly the same
   external references (`TelemetryFactWriter.java:57-69`); a mismatch is
   an `IllegalStateException` and rolls back.
2. **Bound lock waits.** `SET LOCAL lock_timeout = 3000` makes PostgreSQL
   bound every lock attempt in this transaction at 3 seconds
   (`:74`) — per lock attempt, not a global run deadline.
3. **Lock every row first, in deterministic order.** Affected external
   references are sorted ascending (`:78-79`) — the same order
   `TwinSyncService` uses (§6.3) — and each row is loaded with the
   pessimistic locking query `findByExternalRefForUpdate`
   (`:84-96`; repository method at `SystemEntityRepository.java:27-30`).
   A row that disappeared during collection aborts the run. Where the
   persistence context is fresh, this locking query is the first load
   of each entity in the transaction. Exact returned instances are
   retained in `lockedByRef`.
4. **Explicit pessimistic refresh.** Every locked instance is refreshed
   with `EntityManager.refresh(entity, PESSIMISTIC_WRITE, hints)`
   (`:108-111`, hints at `:36-37`) before any mutation. A locking query
   does not refresh an instance that is already managed in the
   persistence context; without this step, validation and the
   `sameFacts` comparison could run against stale state (for example,
   runtime metadata committed by a concurrent transaction while this
   context already held the row). Refreshing before any local change
   reloads the latest committed row and re-acquires the lock.
5. **Revalidate all identities.** Each captured identity is checked
   against its locked row — UUID, externalRef, type, connector
   ownership (`managedBy` still `repository-connector` and unchanged),
   and port (`:113-116`, `revalidate` at `:129-169`) — completing all
   checks before any entity is mutated. Any mismatch throws
   `OwnershipConflictException` and rolls back the whole write: no
   partial telemetry update is ever committed.
6. **Apply and save.** Facts are merged into the exact locked instances
   and saved within the same transaction (`:118-126`). `applyFacts`
   (`:177-197`) builds the `runtime` map — `managedBy:
   telemetry-connector`, `connectorVersion: phase6-v1` (from
   `TelemetryConnector.java:16-17`), the run timestamp as `observedAt`,
   `health {available, status}`, `counters`, and `limitations` — and
   writes only the namespaced `runtime` key
   (`TelemetryConnector.RUNTIME_KEY`), preserving every other metadata
   key. Relationships are never touched by telemetry. `sameFacts`
   (`:199-232`) compares only stored health status/availability and
   counters; the `observedAt` timestamp always advances with the run,
   so staleness is never hidden. The method returns the
   facts-changed flag per externalRef.

Back in `observe()`, the receipt counts `factsUpdated`/`factsUnchanged`
from those returned flags (`TelemetryObservationService.java:95-113`)
and is assembled with the per-service observations, the single global
limitation that trace/log presence is not collected, and the `NOTE`
constant (`:114-125`), which states that missing evidence is reported
as unavailable, never inferred.

## 3. `RestTelemetrySource` — the transport contract

`RestTelemetrySource` is the production `TelemetrySource`
(`RestTelemetrySource.java:19-20`). Its contract is unchanged by #64:

- **Fixed loopback host.** The host is the compile-time constant
  `LOOPBACK_HOST = "127.0.0.1"` (`:22`). Callers supply only an `int`
  port; there is no URL parameter anywhere in the API (`:34,38-39`).
- **Port guard.** `fetch()` rejects ports outside `1..65535` with
  `IllegalArgumentException` before any request (`:35-37`).
- **Exactly two sequential GETs, health first.** `fetch()` calls
  `/actuator/health` and then `/actuator/prometheus` on
  `127.0.0.1:<port>`, in that order, and returns both bodies as one
  `Snapshot` (`:38-40`; `Snapshot` is defined at
  `TelemetrySource.java:15`).
- **Short per-request timeouts, no overall deadline.** The
  `SimpleClientHttpRequestFactory` is configured with a 2-second connect
  timeout and a 2-second read timeout (`RestTelemetrySource.java:27-30`).
  There is no overall collection deadline in `fetch()` or in
  `TelemetryObservationService`: the bound applies per request, so a
  run's collection time grows with the number of services and legs.
- **Transport failures become `null` legs.** Each GET is wrapped so that
  any exception — connection failure, timeout, or error HTTP status —
  returns `null` for that leg instead of throwing (`:43-49`). The
  service layer (§2.5) turns a `null` leg into recorded limitations,
  not fabricated values.

Ports reach this class only from validated twin metadata (§2.2); the raw
bodies returned here are validated by the parsers before any write
(§2.5, §5).

## 4. D24 semantics preserved

D24 (see `DECISIONS.md`) is the decision this flow implements. The
refactor preserves its invariants exactly; only the transaction boundary
moved:

- **Explicit pull, loopback only.** Observation happens only when an
  operator posts to `/api/v1/twin/observations`
  (`ObservationController.java:37-46`), guarded to loopback callers; the
  request body carries no URLs and collection targets come only from
  twin metadata on `127.0.0.1`.
- **Strict allowlist.** Health status is restricted to
  `UP`/`DOWN`/`OUT_OF_SERVICE`/`UNKNOWN`, and exactly six tag-free
  business counter families are admitted: `checkout.success`/
  `checkout.failure` (order), `inventory.reservation.success`/`rejected`
  (inventory), and `payment.authorization.success`/`declined` (payment);
  gateway-service has none (health only). Micrometer exposition names
  map to these logical names in `AllowedCounters`.
- **Fail-closed parsing; privacy violations abort before any write.**
  Labels on an allowlisted counter, unknown business-flavoured
  families, unbounded or malformed payloads, conflicting duplicates,
  and privacy-sensitive content fail the run (details in §5). Because
  validation of every snapshot completes during collection (§2.4–2.5),
  before the writer transaction opens, such a failure writes nothing.
- **Availability is not validity.** An unreachable service is missing
  evidence: it is recorded per-service as unavailable with limitations,
  health is never inferred from missing telemetry, and a fully
  unreachable run still returns a receipt with zero updates and explicit
  limitations. Absent counter families are reported absent — never
  inferred as zero.
- **Namespaced, additive writes.** Facts are written only under the
  `runtime` metadata key of matched connector-managed rows; manual
  rows, other metadata keys, and the entire relationship graph are
  untouched. Phase 4 sync likewise preserves the `runtime` key across
  re-syncs (§6.3).
- **`observedAt` / counting contract.** `observedAt` always advances;
  `factsUpdated` counts services whose health/counters differed and
  `factsUnchanged` counts identical-fact re-observations (§2.6).
- **No fabricated presence evidence.** Trace/log presence is deliberately
  not collected — no existing source offers a privacy-safe presence
  signal without bulk log import or raw trace storage — so every
  receipt carries that limitation.
- **No new surface.** D24 forbids schedulers, watchers, new entity
  types, migrations, dependencies, and new authentication in this flow;
  the refactor conforms — parsers are dependency-free (§5), the trigger
  reuses the existing loopback guard, and no retry, parallelism, or
  global observation deadline was added.

## 5. Parsers and bounds

Both parsers are pure, dependency-free, and fail closed
(`HealthParser`, `PrometheusCounterParser`); `TelemetryObservationService`
usage is described in §2.5.

**`HealthParser`**: rejects empty/blank bodies, trimmed bodies over
65,536 characters, and non-object bodies. It performs a single
dependency-free bounded scan that tracks JSON object depth while
skipping string contents, and selects only the first `"status"` member
at depth 1. Nested component statuses and status-looking text inside
string values are therefore skipped, and escaped characters are handled
by a string reader that consumes escape pairs so escaped quotes or
backslashes cannot end a string early or expose a fake member. An
unterminated string yields no status and fails closed. This is a
bounded depth-tracking scanner, not a complete JSON parser. The
extracted value must still be one of the four known statuses
(`UP`/`DOWN`/`OUT_OF_SERVICE`/`UNKNOWN`). Only the validated status
string becomes a fact; the raw body is never stored. In the service, a
health parse failure is caught per service and recorded as a
limitation (§2.5).

**`PrometheusCounterParser`**: rejects null/blank bodies, payloads over
262,144 characters or 10,000 non-empty, non-comment lines, and any
payload matching the privacy deny-list. Comment and non-sample lines
are ignored. For each sample line: a family outside the allowlist that
contains a business keyword (`checkout`, `reservation`,
`authorization`, `payment`) is rejected as unsupported, while other
families are ignored; an allowlisted family carrying labels is
rejected; values must be non-negative, integral, finite, and within
bound; and conflicting duplicate samples for one family are rejected.
Unlike the health parser, its exceptions abort the whole run (§2.5).

## 6. Persistence and concurrency

### 6.1 `SystemEntity` — identity and metadata storage

`SystemEntity` (`SystemEntity.java:33-140`) is mapped to the
`system_entity` table (`:27-32`, including a unique constraint on
`external_ref`):

- Identity is a generated `UUID` (`@Id`, `GenerationType.UUID`,
  `:35-36`) — external refs are the connector-facing identity, the UUID
  is the row identity.
- `metadata` is a `Map<String, Object>` stored as JSONB
  (`@JdbcTypeCode(SqlTypes.JSON)`, `columnDefinition = "jsonb"`,
  `:52-54`). Telemetry's `runtime` key lives inside this map (§2.6).
- `createdAt`/`updatedAt` are maintained by `@PrePersist`/`@PreUpdate`
  callbacks (`:77-87`).
- **There is no `@Version` field** on `SystemEntity`: concurrency safety
  for the two metadata writers (§6.3–6.4) comes from pessimistic row
  locking with deterministic ordering, not optimistic versioning.

### 6.2 `SystemEntityRepository` — pessimistic locking query

`SystemEntityRepository` extends `JpaRepository<SystemEntity, UUID>` and
declares `findByExternalRef(String)` plus, since #64, the locking query
used by both writers (`SystemEntityRepository.java:27-30`):

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
@Query("select e from SystemEntity e where e.externalRef = :externalRef")
Optional<SystemEntity> findByExternalRefForUpdate(@Param("externalRef") String externalRef);
```

This follows the codebase's existing precedent,
`AuditChainHeadRepository.findHeadForUpdate()`, adapted to `SystemEntity`
with a 3-second lock timeout hint (per lock attempt, not a global
deadline). Both writers additionally execute
`SET LOCAL lock_timeout = 3000` at transaction start
(`TelemetryFactWriter.java:74`, `TwinSyncService.java:87`) so PostgreSQL
enforces the bound server-side for every lock attempt in the
transaction, regardless of provider hint translation.

### 6.3 `TelemetryFactWriter` — writer discipline

Covered in §2.6. In short: one short transaction per observation run;
all row locks acquired in ascending `externalRef` order before any
mutation; every locked instance explicitly refreshed under a pessimistic
write lock (3s hint) before validation; all captured identities
revalidated (UUID, externalRef, type, ownership, port) before any
mutation; facts applied to the exact locked instances and saved in the
same transaction. Lock timeout, identity mismatch, or any database
failure rolls the whole transaction back — no partial update, no
receipt, no automatic retry.

### 6.4 `TwinSyncService` — the other writer of the same rows

Phase 4 structural sync (`TwinSyncService.java:63-189`) remains a single
`@Transactional` method. Since #64 it shares the writer's locking
discipline:

- Affected references are derived from the discovery specs only
  (`:72-75`) — no existing entity is loaded before the lock phase — then
  sorted ascending (`:89-90`) and locked with
  `findByExternalRefForUpdate` (`:92-94`), so the locking query is the
  first load of each affected row wherever the persistence context is
  fresh, and scanner discovery order never dictates lock order.
- Every locked instance is explicitly refreshed with
  `PESSIMISTIC_WRITE` + the 3s hint before any local mutation
  (`:104-110`), so a sync that waited for a concurrent telemetry
  transaction sees the newest committed `runtime` metadata instead of
  overwriting it with stale persistence-context state.
- Only then are specs applied against the exact locked instances
  (`:112-159`): unknown ref → create; connector-owned ref → update in
  place, carrying the existing `runtime` entry over the structural
  merge so Phase 6 annotations survive re-syncs (`:136-147`); existing
  but not connector-owned ref → `OwnershipConflictException`, rolling
  the whole sync back. `isSame()` explicitly excludes the `runtime`
  key (`:196-207`), so a re-sync over unchanged repository facts
  reports entities unchanged even when telemetry has since annotated
  the rows.
- Relationships are de-duplicated before insert
  (`existsBySourceIdAndTargetIdAndRelationshipType` counts the edge
  unchanged instead of saving a duplicate, `:171-177`). New rows need
  no existing-row lock; the `external_ref` unique constraint and
  transaction rollback keep concurrent creation correct.

Because both writers acquire overlapping row locks in the same global
ascending `externalRef` order, concurrent telemetry and sync runs
serialize instead of deadlocking; lock waits are bounded per attempt
(3s) and fail closed with rollback.

## 7. Test infrastructure

**Shared PostgreSQL container.** Integration tests extend
`AbstractPostgresIntegrationTest`, which starts **one**
`postgres:18-alpine` Testcontainer in a static block — one throwaway
database per test JVM, shared by all integration tests — and binds the
Spring datasource to it via `@DynamicPropertySource`. Each Spring test
context's Hikari pool is capped at `maximum-pool-size = 5` with
`minimum-idle = 0`: many contexts share the one container, and the cap
keeps aggregate open connections well under PostgreSQL's default
ceiling.

**Telemetry service tests: real database, fake source.**
`TelemetryObservationServiceTest` is a `@SpringBootTest` against that
real PostgreSQL, constructing `TelemetryObservationService` manually
with a fake in-memory `TelemetrySource` while injecting the
Spring-managed `TelemetryFactWriter` bean, so the writer's transactional
proxy is genuinely exercised. Coverage includes successful annotation,
unchanged-facts-with-advancing-timestamp, changed counters, unavailable
service recorded with limitations, absent families not inferred as
zero, manual-row preservation, unknown-mapping and missing-port
failures without writes, privacy/labels rollback, the empty-twin
failure, unchanged graph/impact shape, and runtime preservation across
re-sync.

**Transaction-refactor tests (issue #64).**
`TelemetryTransactionRefactorTest` pins the new transaction boundary
against real PostgreSQL: collection runs with no active transaction and
zero writes; port, ownership, and delete-and-recreate (UUID mismatch)
changes committed mid-collection each roll back the whole run; a held
row lock fails bounded at the configured 3s timeout (asserted via
elapsed time between 2,500 ms and 10 s, and PostgreSQL SQLState
`55P03`); concurrent observers serialize without deadlock; a sync
running during collection neither deadlocks nor loses runtime; a
dedicated writer-versus-sync test holds each contender's first lock
in a separate transaction — the smallest `target-api:` ref for sync
(every `target-api:` ref sorts before `target-database:`,
`target-service:` and `target-table:` refs, and sync locks in ascending
`externalRef` order) and the gateway service row
`target-service:gateway-service` for the telemetry writer (its first
lock) — queues both writers behind the holder (detected via PostgreSQL
blocking-pid relationships scoped to the holder backend), releases, and
asserts both complete without deadlock with runtime metadata
preserved; and a stale-persistence-context test proves the writer's
refresh by observing an "unchanged" verdict against concurrently
committed identical facts. Concurrency is coordinated with
latches/barriers and lock-state polling — no arbitrary sleeps.

**Lock-ordering unit tests (no database).**
`TwinSyncLockOrderingTest` and `TelemetryFactWriterLockOrderingTest`
use Mockito in the same style to prove, for each writer, that affected
rows are locked in ascending `externalRef` order (even when inputs
arrive in reverse order), that every locked instance is refreshed under
`PESSIMISTIC_WRITE` with the 3s hint, and that no save/mutation happens
before the last lock and refresh — i.e. locks before mutation, on the
exact locked instances. For the writer, the refresh mock additionally
asserts — inside its callback, per entity — that the entity's metadata
contains no `runtime` key yet, proving no runtime mutation happens
before refresh; and the `SET LOCAL lock_timeout` setup is verified
through the returned `Query`'s `executeUpdate()` invocation, ordered
before the first lock.

**Sync refresh regression.** `TwinSyncServiceTest` complements these
with a PostgreSQL test in which the persistence context holds a stale
row while a concurrent observation commits runtime metadata and a
structural change is committed: the subsequent sync must refresh,
restore the structural fields, and preserve the concurrently committed
`runtime` (including its `observedAt`).

**Spring-managed API tests.** `ObservationApiTest` runs through the
Spring application context and the HTTP/controller boundary with a fake
`TelemetrySource` bean, exercising loopback success, empty-body
success, failure without writes, 403 off-loopback, and unchanged graph
size. Like the service tests it substitutes a fake source, so it does
not exercise the `RestTelemetrySource` transport contract (§3); parser
rules themselves are covered by pure unit tests for the two parsers.

## 8. What issue #64 changed — and what it did not

Changed:

- `observe()` no longer opens a transaction around HTTP collection;
  collection and validation happen with no transaction open (§2.4).
- Persistence moved to a dedicated `TelemetryFactWriter` bean with one
  short `@Transactional` write (§2.6); receipts are built only after
  the write commits.
- Immutable `CapturedServiceIdentity` snapshots are taken before
  collection and revalidated after locking (§2.3).
- `SystemEntityRepository.findByExternalRefForUpdate` adds pessimistic
  locking with a 3s hint, backed by transaction-local
  `SET LOCAL lock_timeout = 3000` in both writers (§6.2).
- Both writers lock in ascending `externalRef` order and explicitly
  refresh locked instances before mutation (§6.3–6.4).

Unchanged:

- D24 behaviour in full (§4): trigger, loopback guard, allowlists,
  fail-closed parsing, availability-vs-validity rule, namespaced
  `runtime` writes, `observedAt`/counting contract, `NOTE` wording.
- `RestTelemetrySource` transport contract and timeouts (§3); parsers
  and their bounds (§5).
- Governance boundaries: no changes to authentication, authorization,
  API endpoints or roles, impact/risk calculations, simulation, policy
  semantics, approval or execution boundaries, or the D47/D48 and
  S2-slice restrictions. No migrations, no new dependencies, no
  retries, no parallel collection, no global observation deadline.
