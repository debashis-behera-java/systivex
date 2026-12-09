package com.soubhagya.systivex.telemetry;

import com.soubhagya.systivex.observation.OwnershipConflictException;
import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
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
 * Issue #64: the only database write path for telemetry facts.
 *
 * <p>The observation service collects telemetry outside any transaction and
 * hands immutable {@link CapturedServiceIdentity} snapshots plus
 * {@link ObservedServiceFacts} to this bean. The single {@link #write}
 * transaction sorts affected external references ascending, locks every
 * affected row (locking query first, exact instances retained), explicitly
 * refreshes each locked instance under a pessimistic write lock, revalidates
 * each captured identity (UUID, externalRef, type, ownership, port) before
 * any mutation, then applies and saves atomically. Any failure rolls the
 * transaction back with no partial update and no receipt.</p>
 */
@Service
public class TelemetryFactWriter {

    private static final Map<String, Object> LOCK_TIMEOUT_HINTS =
            Map.of("jakarta.persistence.lock.timeout", 3000);

    private final SystemEntityRepository entities;

    @PersistenceContext private EntityManager entityManager;

    public TelemetryFactWriter(SystemEntityRepository entities) {
        this.entities = entities;
    }

    /**
     * Persists {@code facts} for {@code identities} as one atomic write.
     *
     * @return facts-changed flags keyed by externalRef
     */
    @Transactional
    public Map<String, Boolean> write(
            List<CapturedServiceIdentity> identities,
            List<ObservedServiceFacts> facts,
            Instant now) {
        Map<String, ObservedServiceFacts> factsByRef = new LinkedHashMap<>();
        for (ObservedServiceFacts fact : facts) {
            factsByRef.put(fact.externalRef(), fact);
        }
        Map<String, CapturedServiceIdentity> identityByRef = new LinkedHashMap<>();
        for (CapturedServiceIdentity identity : identities) {
            identityByRef.put(identity.externalRef(), identity);
        }
        if (factsByRef.size() != facts.size()
                || identityByRef.size() != identities.size()
                || !factsByRef.keySet().equals(identityByRef.keySet())) {
            throw new IllegalStateException("Collected facts do not match captured identities");
        }

        // Bound every lock attempt in this transaction at the PostgreSQL
        // level (per-attempt lock_timeout), so the 3s bound is enforced by
        // the server even if the JPA lock-timeout hint is not translated.
        entityManager.createNativeQuery("SET LOCAL lock_timeout = 3000").executeUpdate();

        // Deterministic lock order: ascending externalRef — same order as
        // TwinSyncService, so concurrent writes cannot deadlock.
        List<String> refs = new ArrayList<>(identityByRef.keySet());
        refs.sort(Comparator.naturalOrder());

        // Phase 1: acquire every lock first. findByExternalRefForUpdate is
        // the first load of each entity in this transaction wherever the
        // persistence context is fresh.
        Map<String, SystemEntity> lockedByRef = new LinkedHashMap<>();
        for (String ref : refs) {
            SystemEntity locked =
                    entities.findByExternalRefForUpdate(ref)
                            .orElseThrow(
                                    () ->
                                            new OwnershipConflictException(
                                                    "Twin entity "
                                                            + ref
                                                            + " disappeared during telemetry"
                                                            + " observation; aborting"));
            lockedByRef.put(ref, locked);
        }

        // Phase 1b: explicitly refresh every locked instance under a
        // pessimistic write lock before any local mutation. A locking query
        // does not refresh an instance that is already managed in this
        // persistence context, so without this step validation and the
        // sameFacts comparison could run against stale state (e.g. runtime
        // metadata written by a concurrent transaction while this
        // persistence context already held the row). Refreshing here, before
        // any local change, reloads the latest committed row state and
        // re-acquires the lock; discarding unflushed local state is correct
        // because no local mutation has happened yet in this transaction.
        for (String ref : refs) {
            entityManager.refresh(
                    lockedByRef.get(ref), LockModeType.PESSIMISTIC_WRITE, LOCK_TIMEOUT_HINTS);
        }

        // Phase 2: revalidate all identities before any mutation.
        for (String ref : refs) {
            revalidate(identityByRef.get(ref), lockedByRef.get(ref));
        }

        // Phase 3: apply facts to the exact locked instances and save.
        Map<String, Boolean> changedByRef = new LinkedHashMap<>();
        for (String ref : refs) {
            SystemEntity locked = lockedByRef.get(ref);
            boolean changed = applyFacts(locked, factsByRef.get(ref), now);
            entities.save(locked);
            changedByRef.put(ref, changed);
        }
        return changedByRef;
    }

    private void revalidate(CapturedServiceIdentity captured, SystemEntity locked) {
        String ref = captured.externalRef();
        if (!Objects.equals(captured.id(), locked.getId())) {
            throw new OwnershipConflictException(
                    "Twin entity "
                            + ref
                            + " was deleted and recreated during telemetry"
                            + " observation (UUID mismatch); aborting");
        }
        if (!ref.equals(locked.getExternalRef())) {
            throw new OwnershipConflictException(
                    "Twin entity "
                            + ref
                            + " identity changed during telemetry observation;"
                            + " aborting");
        }
        if (captured.systemEntityType() != locked.getType()) {
            throw new OwnershipConflictException(
                    "Twin entity "
                            + ref
                            + " type changed during telemetry observation;"
                            + " aborting");
        }
        Object marker =
                locked.getMetadata() == null ? null : locked.getMetadata().get("managedBy");
        String currentManagedBy = marker == null ? null : String.valueOf(marker);
        if (!"repository-connector".equals(currentManagedBy)
                || !Objects.equals(captured.managedBy(), currentManagedBy)) {
            throw new OwnershipConflictException(
                    "Twin entity " + ref + " is no longer connector-managed; aborting");
        }
        Object portValue =
                locked.getMetadata() == null ? null : locked.getMetadata().get("port");
        if (TelemetryObservationService.toPort(portValue) != captured.port()) {
            throw new OwnershipConflictException(
                    "Twin entity "
                            + ref
                            + " port changed during telemetry observation;"
                            + " aborting");
        }
    }

    /**
     * Merges validated facts into the namespaced {@code runtime} metadata
     * key, preserving every other key. Returns true when the stored facts
     * (health + counters) differ — the observation timestamp itself always
     * advances so staleness is never hidden.
     */
    private static boolean applyFacts(
            SystemEntity entity, ObservedServiceFacts facts, Instant now) {
        Map<String, Object> runtime = new LinkedHashMap<>();
        runtime.put("managedBy", TelemetryConnector.CONNECTOR_ID);
        runtime.put("connectorVersion", TelemetryConnector.CONNECTOR_VERSION);
        runtime.put("observedAt", now.toString());
        Map<String, Object> health = new LinkedHashMap<>();
        health.put("available", facts.healthAvailable());
        health.put("status", facts.healthStatus());
        runtime.put("health", health);
        Map<String, Object> counters = new LinkedHashMap<>(facts.counters());
        runtime.put("counters", counters);
        runtime.put("limitations", new ArrayList<>(facts.limitations()));

        boolean factsChanged =
                !sameFacts(entity.getMetadata().get(TelemetryConnector.RUNTIME_KEY), facts);
        Map<String, Object> metadata = new HashMap<>(entity.getMetadata());
        metadata.put(TelemetryConnector.RUNTIME_KEY, runtime);
        entity.setMetadata(metadata);
        return factsChanged;
    }

    @SuppressWarnings("unchecked")
    private static boolean sameFacts(Object stored, ObservedServiceFacts facts) {
        if (!(stored instanceof Map<?, ?> map)) {
            return false;
        }
        Object health = map.get("health");
        String storedStatus = null;
        boolean storedAvailable = false;
        if (health instanceof Map<?, ?> healthMap) {
            Object status = healthMap.get("status");
            storedStatus = status == null ? null : String.valueOf(status);
            storedAvailable = Boolean.TRUE.equals(healthMap.get("available"));
        }
        if (storedAvailable != facts.healthAvailable()) {
            return false;
        }
        if (storedStatus == null ? facts.healthStatus() != null
                : !storedStatus.equals(facts.healthStatus())) {
            return false;
        }
        Object counters = map.get("counters");
        Map<String, Long> storedCounters = new LinkedHashMap<>();
        if (counters instanceof Map<?, ?> countersMap) {
            for (Map.Entry<?, ?> entry : countersMap.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof Number number) {
                    storedCounters.put(String.valueOf(entry.getKey()), number.longValue());
                } else {
                    return false;
                }
            }
        }
        return storedCounters.equals(new LinkedHashMap<>(facts.counters()));
    }
}
