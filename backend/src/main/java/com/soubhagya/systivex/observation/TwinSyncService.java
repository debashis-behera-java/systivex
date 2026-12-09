package com.soubhagya.systivex.observation;

import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemRelationship;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import com.soubhagya.systivex.twin.repository.SystemRelationshipRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Phase 4 synchronization: persists a complete {@link DiscoveryResult} into
 * the twin. Discovery runs first and validates fully; only a complete
 * result reaches the writes below, and the whole method is one transaction,
 * so an invalid root, a discovery failure, an ownership conflict, or a
 * database error can never leave a partial graph.
 *
 * <p>Ownership: rows whose {@code externalRef} the connector manages are
 * created or refreshed; rows it does not own (manual records, or any row
 * whose metadata lacks the connector marker) are never modified or
 * deleted. A colliding identity aborts the run with {@link
 * OwnershipConflictException}.
 *
 * <p>Issue #64 locking: existing rows are locked with {@link
 * SystemEntityRepository#findByExternalRefForUpdate} in ascending {@code
 * externalRef} order — the same order the telemetry fact writer uses — and
 * every locked instance is explicitly refreshed under a pessimistic write
 * lock before any local mutation, so a synchronization can never overwrite
 * runtime metadata committed by a concurrent telemetry transaction.
 */
@Service
public class TwinSyncService {

    private static final Map<String, Object> LOCK_TIMEOUT_HINTS =
            Map.of("jakarta.persistence.lock.timeout", 3000);

    private final TargetRepositoryScanner scanner;
    private final SystemEntityRepository entities;
    private final SystemRelationshipRepository relationships;

    @PersistenceContext private EntityManager entityManager;

    public TwinSyncService(
            TargetRepositoryScanner scanner,
            SystemEntityRepository entities,
            SystemRelationshipRepository relationships) {
        this.scanner = scanner;
        this.entities = entities;
        this.relationships = relationships;
    }

    @Transactional
    public SyncResult synchronize(Path root) {
        DiscoveryResult discovered = scanner.scan(root);

        int entitiesCreated = 0;
        int entitiesUpdated = 0;
        int entitiesUnchanged = 0;
        Map<String, SystemEntity> byRef = new HashMap<>();

        Map<String, DiscoveredEntity> specByRef = new LinkedHashMap<>();
        for (DiscoveredEntity spec : discovered.entities()) {
            specByRef.put(spec.externalRef(), spec);
        }

        // Issue #64: acquire pessimistic write locks for every existing row
        // before any mutation, in the same deterministic ascending
        // externalRef order the telemetry fact writer uses. References are
        // derived from the discovery specs only — no existing entity is
        // loaded before this phase, so the locking query is the first load
        // of each affected row in this transaction wherever possible, and
        // scanner discovery order never dictates lock order.
        // Bound every lock attempt in this transaction at the PostgreSQL
        // level (per-attempt lock_timeout), so the 3s bound is enforced by
        // the server even if the JPA lock-timeout hint is not translated.
        entityManager.createNativeQuery("SET LOCAL lock_timeout = 3000").executeUpdate();

        List<String> refs = new ArrayList<>(specByRef.keySet());
        refs.sort(Comparator.naturalOrder());
        Map<String, SystemEntity> lockedByRef = new LinkedHashMap<>();
        for (String ref : refs) {
            entities.findByExternalRefForUpdate(ref).ifPresent(e -> lockedByRef.put(ref, e));
        }

        // Explicitly refresh every locked instance with a pessimistic write
        // lock before any local mutation: a locking query does not refresh
        // an instance already managed in this persistence context. Refresh
        // reloads the latest committed row — including runtime metadata a
        // concurrent telemetry transaction committed while this transaction
        // waited for the lock — so structural updates below preserve the
        // newest runtime key instead of overwriting it with stale state.
        // No local change exists yet, so nothing is discarded.
        for (String ref : refs) {
            SystemEntity locked = lockedByRef.get(ref);
            if (locked != null) {
                entityManager.refresh(
                        locked, LockModeType.PESSIMISTIC_WRITE, LOCK_TIMEOUT_HINTS);
            }
        }

        for (DiscoveredEntity spec : discovered.entities()) {
            SystemEntity existing = lockedByRef.get(spec.externalRef());
            if (existing == null) {
                SystemEntity created =
                        new SystemEntity(
                                spec.type(),
                                spec.name(),
                                spec.externalRef(),
                                spec.environment(),
                                new HashMap<>(spec.metadata()));
                entities.save(created);
                byRef.put(spec.externalRef(), created);
                entitiesCreated++;
            } else if (isConnectorOwned(existing)) {
                if (isSame(existing, spec)) {
                    byRef.put(spec.externalRef(), existing);
                    entitiesUnchanged++;
                } else {
                    existing.setType(spec.type());
                    existing.setName(spec.name());
                    existing.setEnvironment(spec.environment());
                    // Phase 6 runtime annotations live under a namespaced key
                    // and survive structural re-syncs; they are never part of
                    // the repository-connector fact set.
                    Map<String, Object> merged = new HashMap<>(spec.metadata());
                    Object runtime =
                            existing.getMetadata() == null
                                    ? null
                                    : existing.getMetadata().get(
                                            com.soubhagya.systivex.telemetry.TelemetryConnector
                                                    .RUNTIME_KEY);
                    if (runtime != null) {
                        merged.put(
                                com.soubhagya.systivex.telemetry.TelemetryConnector.RUNTIME_KEY,
                                runtime);
                    }
                    existing.setMetadata(merged);
                    entities.save(existing);
                    byRef.put(spec.externalRef(), existing);
                    entitiesUpdated++;
                }
            } else {
                throw new OwnershipConflictException(
                        "Twin entity " + spec.externalRef()
                                + " already exists and is not connector-managed; "
                                + "rename it or delete it before synchronizing");
            }
        }

        int relationshipsCreated = 0;
        int relationshipsUnchanged = 0;
        for (DiscoveredRelationship spec : discovered.relationships()) {
            SystemEntity source = byRef.get(spec.sourceRef());
            SystemEntity target = byRef.get(spec.targetRef());
            if (source == null || target == null) {
                throw new IllegalStateException(
                        "Discovery produced an edge with an unresolved endpoint: "
                                + spec.sourceRef() + " -> " + spec.targetRef());
            }
            if (relationships.existsBySourceIdAndTargetIdAndRelationshipType(
                    source.getId(), target.getId(), spec.type())) {
                relationshipsUnchanged++;
            } else {
                relationships.save(new SystemRelationship(source, target, spec.type()));
                relationshipsCreated++;
            }
        }

        return new SyncResult(
                entitiesCreated,
                entitiesUpdated,
                entitiesUnchanged,
                relationshipsCreated,
                relationshipsUnchanged,
                root.toAbsolutePath().normalize().toString(),
                GitRevision.readShortHead(root).orElse(null),
                Instant.now());
    }

    private static boolean isConnectorOwned(SystemEntity entity) {
        return TargetRepositoryScanner.CONNECTOR_ID.equals(
                entity.getMetadata() == null ? null : entity.getMetadata().get("managedBy"));
    }

    private static boolean isSame(SystemEntity existing, DiscoveredEntity spec) {
        // Runtime annotations are excluded: a re-sync over unchanged
        // repository facts reports unchanged even when Phase 6 observations
        // have annotated the row since the last sync.
        Map<String, Object> stored =
                existing.getMetadata() == null ? Map.of() : new HashMap<>(existing.getMetadata());
        stored.remove(com.soubhagya.systivex.telemetry.TelemetryConnector.RUNTIME_KEY);
        return existing.getType() == spec.type()
                && Objects.equals(existing.getName(), spec.name())
                && Objects.equals(existing.getEnvironment(), spec.environment())
                && Objects.equals(stored, spec.metadata());
    }
}
