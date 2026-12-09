package com.soubhagya.systivex.telemetry;

import com.soubhagya.systivex.observation.OwnershipConflictException;
import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import com.soubhagya.systivex.twin.service.EntityNotFoundException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Phase 6 observation: annotates the existing connector-managed
 * {@code target-service:*} entities with validated runtime evidence.
 *
 * <p>Flow per run: load managed services (sorted) → validate identity
 * (port) → collect raw snapshots → validate every payload (parsers fail
 * closed; a privacy or allowlist violation aborts the whole run before any
 * write) → hand the validated facts to {@link TelemetryFactWriter}, which
 * applies them in one short write transaction after collection. Transport
 * failures are
 * not validation failures: an unreachable service is recorded as
 * unavailable with a limitation, and a run where nothing was reachable
 * still returns a receipt that proves nothing was observed (zero updates
 * plus explicit limitations) instead of claiming success.
 *
 * <p>Writes touch only the namespaced {@code runtime} metadata key of
 * matched services. Manual rows, all other metadata keys, and the entire
 * relationship graph are never modified, so Phase 5 impact semantics are
 * unaffected. Trace/log presence is deliberately not collected: no
 * existing source offers a privacy-safe presence signal without bulk log
 * import or raw trace storage, so the receipt carries that limitation
 * instead of fabricated evidence.
 */
@Service
public class TelemetryObservationService {

    static final String NOTE =
            "Runtime evidence annotated from validated local health/counter sources;"
                    + " missing evidence is reported as unavailable, never inferred."
                    + " Verify against the twin and live backend state before acting on it.";

    private final SystemEntityRepository entities;
    private final TelemetrySource source;
    private final TelemetryFactWriter telemetryFactWriter;

    public TelemetryObservationService(
            SystemEntityRepository entities,
            TelemetrySource source,
            TelemetryFactWriter telemetryFactWriter) {
        this.entities = entities;
        this.source = source;
        this.telemetryFactWriter = telemetryFactWriter;
    }

    /**
     * Runs one observation: reads connector-managed services, collects and
     * validates telemetry over HTTP entirely outside any database
     * transaction, then persists the validated facts through {@link
     * TelemetryFactWriter} in a single short write transaction. The receipt
     * is built only after that write commits; if the write transaction
     * fails, no receipt is returned.
     */
    public ObservationReceipt observe() {
        Instant now = Instant.now();
        List<SystemEntity> managed = managedServices();
        if (managed.isEmpty()) {
            throw new EntityNotFoundException(
                    "No connector-managed target services observed;"
                            + " synchronize the twin first (POST /api/v1/twin/sync)");
        }
        Map<SystemEntity, Integer> ports = validateIdentity(managed);
        // Freeze immutable identities before any HTTP collection so the
        // writer can detect deletion/recreation, ownership, or port changes
        // that happen while telemetry is being collected. No database write
        // transaction is open during collection below.
        List<CapturedServiceIdentity> captured =
                managed.stream()
                        .map(
                                entity ->
                                        CapturedServiceIdentity.from(entity, ports.get(entity)))
                        .toList();
        List<ObservedServiceFacts> collected = collectAll(managed, ports);

        // The single write transaction. If it fails (lock timeout, identity
        // mismatch, database error) it rolls back completely and no receipt
        // is returned.
        Map<String, Boolean> changedByRef = telemetryFactWriter.write(captured, collected, now);

        int updated = 0;
        int unchanged = 0;
        List<ServiceObservation> services = new ArrayList<>();
        for (ObservedServiceFacts facts : collected) {
            boolean factsChanged = changedByRef.get(facts.externalRef());
            if (factsChanged) {
                updated++;
            } else {
                unchanged++;
            }
            services.add(
                    new ServiceObservation(
                            facts.externalRef(),
                            facts.healthStatus(),
                            facts.healthAvailable(),
                            facts.counters(),
                            factsChanged,
                            facts.limitations()));
        }
        List<String> limitations = new ArrayList<>();
        limitations.add(
                "trace/log presence not collected: no privacy-safe presence"
                        + " signal exists without bulk log import or raw trace storage");
        return new ObservationReceipt(
                now,
                services.size(),
                updated,
                unchanged,
                List.copyOf(services),
                List.copyOf(limitations),
                NOTE);
    }

    private List<SystemEntity> managedServices() {
        return entities.findAll().stream()
                .filter(e -> e.getType() == SystemEntityType.SERVICE)
                .filter(e -> e.getExternalRef() != null && e.getExternalRef().startsWith("target-service:"))
                .filter(TelemetryObservationService::isConnectorOwned)
                .sorted(Comparator.comparing(SystemEntity::getExternalRef))
                .toList();
    }

    public static boolean isConnectorOwned(SystemEntity entity) {
        return "repository-connector".equals(
                entity.getMetadata() == null ? null : entity.getMetadata().get("managedBy"));
    }

    private static Map<SystemEntity, Integer> validateIdentity(List<SystemEntity> managed) {
        Map<SystemEntity, Integer> ports = new LinkedHashMap<>();
        for (SystemEntity entity : managed) {
            String shortName = entity.getExternalRef().substring("target-service:".length());
            if (!AllowedCounters.SERVICE_FAMILIES.containsKey(shortName)) {
                throw new OwnershipConflictException(
                        "Unknown service mapping for " + entity.getExternalRef()
                                + "; telemetry ingestion supports only known target services");
            }
            Object port = entity.getMetadata() == null ? null : entity.getMetadata().get("port");
            int value = toPort(port);
            if (value < 1 || value > 65535) {
                throw new OwnershipConflictException(
                        "Service " + entity.getExternalRef()
                                + " has no valid port in twin metadata; cannot observe");
            }
            ports.put(entity, value);
        }
        return ports;
    }

    static int toPort(Object port) {
        if (port instanceof Number number) {
            return number.intValue();
        }
        if (port instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    private List<ObservedServiceFacts> collectAll(
            List<SystemEntity> managed, Map<SystemEntity, Integer> ports) {
        List<ObservedServiceFacts> collected = new ArrayList<>();
        for (SystemEntity entity : managed) {
            TelemetrySource.Snapshot snapshot = source.fetch(ports.get(entity));
            collected.add(validateSnapshot(entity, snapshot));
        }
        return collected;
    }

    private static ObservedServiceFacts validateSnapshot(
            SystemEntity entity, TelemetrySource.Snapshot snapshot) {
        String shortName = entity.getExternalRef().substring("target-service:".length());
        Set<String> expected = AllowedCounters.SERVICE_FAMILIES.get(shortName);
        List<String> limitations = new ArrayList<>();

        String healthStatus = null;
        boolean healthAvailable = false;
        if (snapshot != null && snapshot.healthBody() != null) {
            try {
                healthStatus = HealthParser.parse(snapshot.healthBody());
                healthAvailable = true;
            } catch (IllegalArgumentException e) {
                limitations.add("health unavailable (" + e.getMessage() + ")");
            }
        } else {
            limitations.add("health unavailable (no response from service)");
        }

        Map<String, Long> counters = new LinkedHashMap<>();
        if (snapshot != null && snapshot.metricsBody() != null) {
            // Parser failure aborts the whole run (fail-closed): the payload
            // was reachable but invalid or privacy-sensitive.
            Map<String, Long> parsed = PrometheusCounterParser.parse(snapshot.metricsBody());
            for (Map.Entry<String, Long> entry : parsed.entrySet()) {
                if (expected.contains(entry.getKey())) {
                    counters.put(entry.getKey(), entry.getValue());
                }
            }
            for (String family : expected) {
                if (!counters.containsKey(family)) {
                    limitations.add(
                            "counter " + family + " not exposed by service; no value inferred");
                }
            }
        } else {
            limitations.add("counters unavailable (no response from service)");
            for (String family : expected) {
                limitations.add(
                        "counter " + family + " not exposed by service; no value inferred");
            }
        }
        if (expected.isEmpty()) {
            limitations.add("no business counters defined for this service; health only");
        }
        return new ObservedServiceFacts(
                entity.getExternalRef(),
                toPort(entity.getMetadata().get("port")),
                healthStatus,
                healthAvailable,
                Map.copyOf(counters),
                List.copyOf(limitations));
    }

    // Fact persistence (applyFacts/sameFacts) lives in TelemetryFactWriter,
    // the single transactional write path for telemetry facts.
}
