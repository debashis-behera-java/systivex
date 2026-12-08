# Telemetry transaction flow

> **Current implementation baseline — pre-refactor**
>
> This document describes the telemetry observation flow **as implemented in
> the current checkout** (`main` at
> `9c21b1169a4e0d876096e9f94679a218f44bc2d0`). It is a baseline for
> maintainers and contributors, not a design for future work. The planned
> refactor that moves HTTP collection out of the JPA write transaction is
> tracked separately in issue
> [#64](https://github.com/soubhagya-behera/Systivex/issues/64); nothing in
> that future architecture is implemented yet, and this document must not be
> read as describing it. The governing product decision for the behaviour
> documented here is D24 in [`DECISIONS.md`](../DECISIONS.md) (D24,
> `DECISIONS.md:446-492`); the phase summary lives in
> [`ARCHITECTURE.md`](../ARCHITECTURE.md).

All source references below are `path:line` against the baseline commit
above. If production code moves, this document and its references should be
updated in the same change.

## 1. The flow at a glance

An operator explicitly triggers one observation run:

- `POST /api/v1/twin/observations` with an empty (or absent) body
  (`ObservationController.java:34-39`); there is no scheduler, poller, or
  watcher (`ObservationController.java:11-21`).
- The controller first applies the loopback guard and refuses non-loopback
  callers (`ObservationController.java:40-46`).
- It then calls `TelemetryObservationService.observe()`
  (`ObservationController.java:46`).

`observe()` is annotated `@Transactional`
(`TelemetryObservationService.java:56-57`), so **one database transaction
covers the whole run**: the managed-service read, identity/port validation,
the blocking HTTP collection, payload validation, the per-service saves,
and receipt construction all execute inside that single transaction
(`TelemetryObservationService.java:56-101`). In order:

1. Capture one run timestamp, `Instant.now()`
   (`TelemetryObservationService.java:58`).
2. Load the connector-managed services (`:59`).
3. Validate identity and ports for every managed service (`:65`).
4. Collect and validate raw snapshots for all services (`:66`).
5. Apply the validated facts to each entity and save it, one
   `entities.save(...)` per service (`:71-88`).
6. Build and return the `ObservationReceipt` (`:89-100`).

If no managed services exist, the run fails fast with
`EntityNotFoundException` advising the caller to synchronize the twin
first (`TelemetryObservationService.java:60-64`).

## 2. `TelemetryObservationService` step by step

### 2.1 `managedServices()` — which rows are observed

`managedServices()` (`TelemetryObservationService.java:103-110`) loads
**all** entities with `entities.findAll()` (`:104`) and keeps those that:

- are of type `SERVICE` (`:105`);
- have a non-null `externalRef` starting with `target-service:` (`:106`);
- are connector-owned, i.e. `metadata.managedBy` equals
  `repository-connector` (`:107`, `isConnectorOwned` at `:112-115`).

The result is sorted by `externalRef` (`:108`), so collection order is
deterministic. Manual rows and rows owned by anyone else are never
selected — and therefore never modified by telemetry.

### 2.2 `validateIdentity()` / `toPort()` — identity and port validation

`validateIdentity()` (`TelemetryObservationService.java:117-136`) runs for
**every** managed service before any HTTP call is made (`:65` precedes
`:66`):

- The short name is the `externalRef` with the `target-service:` prefix
  stripped (`:120`). It must be a key of `AllowedCounters.SERVICE_FAMILIES`
  (`:121`); an unknown mapping aborts the run with
  `OwnershipConflictException` (`:122-125`).
- The port is read from twin metadata (`metadata.port`, `:126`) and
  converted by `toPort()` (`:138-150`): a `Number` contributes its
  `intValue()` (`:139-141`), a `String` is trimmed and parsed (`:142-148`),
  and anything else — including unparseable text — yields `-1`
  (`:146,149`).
- A converted value outside `1..65535` aborts the run with
  `OwnershipConflictException` (`:128-132`).

Validated ports are kept in a `LinkedHashMap` keyed by entity (`:118,133`),
preserving the sorted managed-service order for collection.

### 2.3 `collectAll()` — blocking HTTP inside the transaction

`collectAll()` (`TelemetryObservationService.java:152-160`) iterates the
managed services in order and, for each one, calls
`source.fetch(port)` (`:156`) and immediately validates the returned
snapshot (`:157`). These are blocking loopback HTTP calls, and they happen
**inside** the `@Transactional observe()` boundary described in §1: no
collection happens before the transaction opens, and no write happens
before collection and validation of every service have completed.

### 2.4 `validateSnapshot()` — transport failure vs. invalid payload

`validateSnapshot()` (`TelemetryObservationService.java:162-214`) treats
the two legs differently, and that distinction is the core of D24's
availability-vs-validity rule:

- **Health leg — failure is a limitation, not an abort.** If the snapshot
  or its health body is present, `HealthParser.parse(...)` runs (`:170-173`).
  An `IllegalArgumentException` from the parser is caught and recorded as
  a `"health unavailable (...)"` limitation (`:174-176`). A missing health
  body records `"health unavailable (no response from service)"`
  (`:177-179`). Either way the service is recorded as unavailable, never
  as inferred health.
- **Metrics leg — failure aborts the whole run.** If a metrics body is
  present, `PrometheusCounterParser.parse(...)` runs (`:182-185`) and its
  `IllegalArgumentException` is deliberately **not** caught here: a
  reachable-but-invalid or privacy-sensitive payload aborts the entire
  run before any write (`:183-185`). Parsed counters are then filtered to
  the families expected for that specific service (`:186-190`), so one
  service's counters are never attributed to another.
- **Absent families are limitations, never zeroes.** Every expected family
  missing from the parsed counters adds a
  `"counter ... not exposed by service; no value inferred"` limitation
  (`:191-195`). When the metrics leg is missing entirely, the unavailable
  limitation is recorded plus one such limitation per expected family
  (`:197-202`).
- **Gateway is health-only.** A service whose expected set is empty adds
  `"no business counters defined for this service; health only"`
  (`:204-206`).

The result is an `ObservedServiceFacts` carrying the external ref, the
re-derived port, health status/availability, the filtered counters, and
the limitations (`:207-213`).

### 2.5 Applying facts: `applyFacts()`, `sameFacts()`, and the receipt

Back in `observe()`, each collected fact set is matched to its entity
(`findManaged`, `:72` and `:216-223`), applied, counted, and saved
(`:73-88`):

- `applyFacts()` (`TelemetryObservationService.java:231-250`) builds a
  fresh `runtime` map containing `managedBy: telemetry-connector` and
  `connectorVersion: phase6-v1` (from `TelemetryConnector.java:16-17`),
  the run timestamp as `observedAt` (`:234-236`), a `health` object with
  `available`/`status` (`:237-240`), the `counters` map (`:241-242`), and
  the `limitations` list (`:243`).
- Only the namespaced `runtime` key (`TelemetryConnector.java:20`) is
  written: the entity's existing metadata map is copied, the `runtime`
  entry is replaced, and every other metadata key is preserved
  (`:245-248`). Relationships are never touched by telemetry.
- `sameFacts()` (`:252-285`) decides whether the stored facts changed by
  comparing **only** the stored health status/availability (`:257-271`)
  and the stored counters (`:272-284`) against the new facts. The
  `observedAt` timestamp and the limitations list are not part of the
  comparison — by design below.
- The save loop counts `factsUpdated` vs. `factsUnchanged` from that
  comparison (`:74-78`), calls `entities.save(entity)` once per service
  (`:79`), and appends a `ServiceObservation` to the receipt regardless
  of whether the facts changed (`:80-87`).
- The receipt (`:93-100`) carries the single run timestamp, the service
  count, both counters, the per-service observations, one global
  limitation — trace/log presence is not collected (see §4) — and the
  `NOTE` constant (`:43-46`), which states that missing evidence is
  reported as unavailable, never inferred.

Two consequences follow from the current code and are contractual (D24,
`DECISIONS.md:479-484`):

- **`observedAt` always advances.** `applyFacts()` writes the current
  run's timestamp into `runtime` on every run (`:236`), even when
  `sameFacts()` reports the facts unchanged, and the entity is saved
  unconditionally (`:79`). A repeat run with identical facts therefore
  reports `factsUnchanged` while its stored timestamp still moves —
  staleness is never hidden (`:225-229`).
- **`factsUpdated` counts fact changes, not runs.**
  `factsUpdated`/`factsUnchanged` reflect the health+counters comparison
  in `sameFacts()` (`:265-284`); a run where nothing was reachable still
  returns a receipt with zero updates and explicit per-service
  limitations rather than claiming success
  (`TelemetryObservationService.java:26-30`).

## 3. `RestTelemetrySource` — the transport contract

`RestTelemetrySource` is the production `TelemetrySource`
(`RestTelemetrySource.java:19-20`). Its contract, in the current code:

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
  service layer (§2.4) turns a `null` leg into recorded limitations,
  not fabricated values.

Ports reach this class only from validated twin metadata (§2.2); the raw
bodies returned here are validated by the parsers before any write
(§2.4, §5).

## 4. D24 semantics preserved by the current implementation

D24 (`DECISIONS.md:446-492`) is the decision this flow implements. The
current code preserves the following D24 invariants; the key runtime
behaviours are covered by the tests described in §7:

- **Explicit pull, loopback only.** Observation happens only when an
  operator posts to `/api/v1/twin/observations`
  (`ObservationController.java:37-46`), guarded to loopback callers; the
  request body carries no URLs (`ObservationController.java:18-20,34-35`)
  and collection targets come only from twin metadata on `127.0.0.1`
  (D24, `DECISIONS.md:448-458,488-490`).
- **Strict allowlist.** Health status is restricted to
  `UP`/`DOWN`/`OUT_OF_SERVICE`/`UNKNOWN` (`HealthParser.java:28-29`), and
  exactly six tag-free business counter families are admitted
  (`AllowedCounters.java:34-41`): `checkout.success`/`checkout.failure`
  (order), `inventory.reservation.success`/`rejected` (inventory), and
  `payment.authorization.success`/`declined` (payment); gateway-service
  has none (health only) (`AllowedCounters.java:49-59`,
  `DECISIONS.md:459-465`). Micrometer exposition names map to these
  logical names in `AllowedCounters.java:34-41`.
- **Fail-closed parsing; privacy violations abort before any write.**
  Labels on an allowlisted counter, unknown business-flavoured families,
  unbounded or malformed payloads, conflicting duplicates, and
  privacy-sensitive content (credentials, tokens, `CUST-`/`SKU-`
  identifiers) fail the run (details in §5; `DECISIONS.md:466-470`).
  Because validation of every snapshot completes in `collectAll()`
  before the save loop starts (§2.3–2.5), such a failure writes nothing.
- **Availability is not validity.** An unreachable service is missing
  evidence: it is recorded per-service as unavailable with limitations,
  health is never inferred from missing telemetry, and a fully
  unreachable run still returns a receipt with zero updates and explicit
  limitations (`TelemetryObservationService.java:168-206`,
  `DECISIONS.md:471-478`). Absent counter families are reported absent —
  never inferred as zero (`DECISIONS.md:465-466`).
- **Namespaced, additive writes.** Facts are written only under the
  `runtime` metadata key (`TelemetryConnector.java:19-20`) of matched
  connector-managed rows; manual rows, other metadata keys, and the
  entire relationship graph are untouched
  (`TelemetryObservationService.java:32-35,245-248`;
  `DECISIONS.md:485-488`). Phase 4 sync likewise preserves the `runtime`
  key across re-syncs (§6.3).
- **`observedAt` / counting contract.** `observedAt` always advances;
  `factsUpdated` counts services whose health/counters differed and
  `factsUnchanged` counts identical-fact re-observations (§2.5;
  `DECISIONS.md:479-484`).
- **No fabricated presence evidence.** Trace/log presence is deliberately
  not collected — no existing source offers a privacy-safe presence
  signal without bulk log import or raw trace storage — so every receipt
  carries that limitation (`TelemetryObservationService.java:35-38,90-92`;
  `DECISIONS.md:476-478`).
- **No new surface.** D24 forbids schedulers, watchers, new entity types,
  migrations, dependencies, and new authentication in this flow
  (`DECISIONS.md:456-458,489-490`); the current code conforms — the
  parsers are dependency-free (§5) and the trigger reuses the existing
  loopback guard.

## 5. Parsers and bounds

Both parsers are pure, dependency-free, and fail closed
(`HealthParser.java:5-22`; `PrometheusCounterParser.java:12-36`).

**`HealthParser`** (`HealthParser.java:23-131`): rejects empty/blank
bodies (`:40-42`), trimmed bodies over 65,536 characters (`:25,43-46`),
and non-object bodies (`:47-49`). It then performs a single
dependency-free bounded scan (`topLevelStatus`, `:61-98`) that tracks
JSON object depth while skipping string contents, and selects only the
first `"status"` member at depth 1 (`:84`). Nested component statuses
and status-looking text inside string values are therefore skipped, and
escaped characters are handled by a string reader that consumes escape
pairs so escaped quotes or backslashes cannot end a string early or
expose a fake member (`readString`, `:108-130`, escape handling at
`:122-123`). An unterminated string — including an unterminated status
value — yields no status and fails closed (`:50-53,129`). This is a
bounded depth-tracking scanner, not a complete JSON parser. The
extracted value must still be one of the four known statuses
(`:28-29,54-58`). Only the validated status string becomes a fact; the
raw body is never stored (`:8-11`). In the service, a health parse
failure is caught per service and recorded as a limitation (§2.4).

**`PrometheusCounterParser`** (`PrometheusCounterParser.java:38-142`):
rejects null/blank bodies (`:60-62`), payloads over 262,144 characters
or 10,000 non-empty, non-comment lines (`:40-41,63-66,73-82`) — the count
increments for every such line before sample matching, so lines later
ignored as non-samples still count toward the bound (the exception
message calls them "samples," `:79-82`) — and any payload matching the
privacy deny-list (`:43-47,67-70`). Comment and non-sample lines are
ignored (`:73-88`). For each sample line: a family outside the allowlist
that contains a business keyword (`checkout`, `reservation`,
`authorization`, `payment`; `AllowedCounters.java:67-68`) is rejected as
unsupported, while other families are ignored
(`PrometheusCounterParser.java:91-98`); an allowlisted family carrying
labels is rejected (`:99-102`); values must be non-negative, integral,
finite, and within bound (`:124-141`); and conflicting duplicate samples
for one family are rejected (`:103-109`). Unlike the health parser, its
exceptions abort the whole run (§2.4).

## 6. Persistence and concurrency baseline

### 6.1 `SystemEntity` — identity and metadata storage

`SystemEntity` (`SystemEntity.java:33-140`) is mapped to the `system_entity`
table (`:27-32`, including a unique constraint on `external_ref`):

- Identity is a generated `UUID` (`@Id`, `GenerationType.UUID`,
  `:35-37`) — external refs are the connector-facing identity, the UUID
  is the row identity.
- `metadata` is a `Map<String, Object>` stored as JSONB
  (`@JdbcTypeCode(SqlTypes.JSON)`, `columnDefinition = "jsonb"`,
  `:52-54`). Telemetry's `runtime` key lives inside this map (§2.5).
- `createdAt`/`updatedAt` are maintained by `@PrePersist`/`@PreUpdate`
  callbacks (`:56-60,77-87`).
- **There is no `@Version` field anywhere in `SystemEntity`** — the
  entity's fields are exactly those at `:35-60` and its imports
  (`:3-19`) contain no versioning annotation. There is therefore no
  optimistic-locking guard on telemetry's read-modify-write of the
  metadata map today.

### 6.2 `SystemEntityRepository` — plain derived query, no locking

`SystemEntityRepository` (`SystemEntityRepository.java:8-11`) extends
`JpaRepository<SystemEntity, UUID>` and declares exactly one custom
method, `findByExternalRef(String)` (`:10`). There is no locking query,
no `@Lock`, and no pessimistic or optimistic variant — the telemetry
flow's `findAll()` read (`TelemetryObservationService.java:104`) and
per-entity `save(...)` (`:79`) are plain repository calls.

The codebase's existing pessimistic-locking precedent is elsewhere:
`AuditChainHeadRepository.findHeadForUpdate()`
(`AuditChainHeadRepository.java:18-20`) loads the single chain-head row
under `@Lock(LockModeType.PESSIMISTIC_WRITE)` so sequence allocation is
gap-free. It has no timeout hint, and nothing equivalent exists yet for
`SystemEntity`.

### 6.3 `TwinSyncService` — the other writer of the same rows

Phase 4 structural sync (`TwinSyncService.java:44-129`) is also a single
`@Transactional` method (`:44-45`) — and, notably, it runs the repository
scan *inside* that transaction (`scanner.scan(root)` at `:46`), then
processes entities in the order supplied by `DiscoveryResult` (`:52`;
`DiscoveryResult` itself only copies the lists it is given and imposes
no sorted `externalRef` ordering, `DiscoveryResult.java:10-15`, so this
order is not a guaranteed shared lock order). For each spec it performs
a plain `findByExternalRef` read (`:53`):

- unknown ref → create (`:54-64`);
- connector-owned ref → update in place; crucially, the existing
  `runtime` metadata entry is carried over the structural merge so
  Phase 6 annotations survive re-syncs (`:65-92`, preservation at
  `:73-88`);
- existing but not connector-owned ref → `OwnershipConflictException`
  (`:93-98`).

Its `isSame()` comparison explicitly excludes the `runtime` key
(`:136-147`, removal at `:142`), so a re-sync over unchanged repository
facts reports entities unchanged even when telemetry has since annotated
the rows. Relationships are de-duplicated before insert:
`existsBySourceIdAndTargetIdAndRelationshipType(...)`
(`:111-117`, declared at `SystemRelationshipRepository.java:21-22`)
counts the edge unchanged instead of saving a duplicate
(`TwinSyncService.java:111-117`). Telemetry itself never writes
relationships (§4).

**Baseline implication.** Both writers (`observe()` and `synchronize()`)
read-modify-write the same JSONB metadata map with no `@Version` and no
locking repository query (§6.1–6.2). Writes are transactionally atomic,
but atomicity is not concurrency safety: with no entity-level optimistic
or pessimistic locking guard, concurrent updates to the same row may
overwrite one another. Closing that gap is future work (§8), not current
behaviour — it is the concurrency gap tracked by issue #64.

## 7. Test infrastructure

**Shared PostgreSQL container.** Integration tests extend
`AbstractPostgresIntegrationTest`, which starts **one**
`postgres:18-alpine` Testcontainer (`AbstractPostgresIntegrationTest.java:19-24`)
in a static block — one throwaway database per test JVM, shared by all
integration tests (`:10-14`) — and binds the Spring datasource to it via
`@DynamicPropertySource` (`:26-45`). Each Spring test context's Hikari
pool is capped at `maximum-pool-size = 5` with `minimum-idle = 0`
(`:37-38`), with the rationale documented at `:31-36`: many contexts
share the one container, and the cap keeps the aggregate open
connections well under PostgreSQL's default ceiling.

**Telemetry service tests: real database, fake source.**
`TelemetryObservationServiceTest` is a `@SpringBootTest` against that
real PostgreSQL (`TelemetryObservationServiceTest.java:33-34`), but it
does **not** exercise `RestTelemetrySource` or any live HTTP. It
constructs the service manually with a fake in-memory `TelemetrySource`
(`service()` at `:47-49`: `port -> snapshots.get(port)` over a map
populated per test), synchronizes the real `target-services` tree into
the twin in `@BeforeEach` (`:51-71`), and then drives `observe()`
directly. Its coverage includes successful annotation (`:73-101`),
unchanged-facts-with-advancing-timestamp (`:103-115`), changed counters
(`:117-130`), unavailable service recorded with limitations (`:132-148`),
absent families not inferred as zero (`:150-160`), manual-row
preservation (`:162-179`), unknown-mapping and missing-port failures
without writes (`:181-214`), privacy/labels rollback (`:216-229`), the
empty-twin failure (`:231-239`), unchanged graph/impact shape
(`:241-254`), and runtime preservation across re-sync (`:256-266`).

**Spring-managed API tests.** `ObservationApiTest` complements the
directly constructed service tests above: it runs through the Spring
application context and the HTTP/controller boundary
(`ObservationApiTest.java:36-54`), with a `@Primary` fake
`TelemetrySource` bean backed by a static snapshot map (`:41-50`,
populated and synchronized in `setUp` at `:58-76`). It exercises loopback
success with a bounded receipt (`:78-95`), empty-body success
(`:97-105`), failure without writes (`:107-123`), 403 off-loopback
(`:125-140`), and unchanged graph size (`:142-154`). Its
failure-without-writes test injects a labelled counter (`:109-110`) that
fails validation during collection, before any write (§2.3) — so it
proves the HTTP surface and the no-writes outcome, **not** transactional
rollback of partial writes or transaction-boundary behaviour. Like
`TelemetryObservationServiceTest`, it substitutes a fake source, so it
does not exercise the `RestTelemetrySource` transport contract (§3).

Two consequences matter for maintainers reading these tests:

- Because the service is constructed with `new` (`:47-49`) rather than
  obtained as a Spring bean, calls to `observe()` in these tests do not
  pass through the `@Transactional` proxy — so today **no test proves
  transaction-boundary behaviour** (e.g. that no write survives a
  mid-run failure). The no-writes outcomes above are guaranteed by
  validation ordering (§2.3: all snapshots are collected and validated
  before the first save), which the tests do pin.
- The fake source replaces the whole transport layer, so these tests
  prove service + parser + persistence behaviour, not the
  `RestTelemetrySource` HTTP contract (§3). Parser rules themselves are
  covered by pure unit tests for the two parsers. Closing the
  transaction-boundary and transport-contract gaps is part of the
  follow-up work in §8, not something to assume from the current suite.

## 8. Why issue #64 exists — future work, not current behaviour

Everything above is the **current** implementation. The reason issue
[#64](https://github.com/soubhagya-behera/Systivex/issues/64) (“keep
telemetry HTTP collection outside the JPA write transaction”) exists is
visible in §2.3 and §3: as written today, `observe()` holds one
transaction open for the entire run, including sequential blocking HTTP
calls bounded only per request (2-second connect/read timeouts, two legs
per service, no overall deadline). Slow or hanging target services
therefore stretch the transaction — and with it the database resources
it holds — for the duration of network I/O, before any fact is written.

The intended future direction, owned by Debashish under #64's existing
plan-first approval gate, is to collect and validate telemetry **outside**
a short final write transaction, while preserving the atomicity and
all-or-nothing failure semantics documented above. For the avoidance of
doubt, the following are **not implemented today** and must not be
described as current behaviour:

- a separate telemetry fact-writer component/class;
- pessimistic locking (or any locking query) in
  `SystemEntityRepository`;
- a lock timeout (such as 3 seconds) on telemetry writes;
- the refactored transaction architecture itself, or any concurrency
  fix proposed by #64.

When #64 lands, this document's baseline sections should be revised in
the same change so that “current implementation” never silently becomes
aspirational.
