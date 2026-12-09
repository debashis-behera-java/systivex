package com.soubhagya.systivex.observation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.soubhagya.systivex.telemetry.ObservationReceipt;
import com.soubhagya.systivex.telemetry.TelemetryConnector;
import com.soubhagya.systivex.telemetry.TelemetryFactWriter;
import com.soubhagya.systivex.telemetry.TelemetryObservationService;
import com.soubhagya.systivex.telemetry.TelemetrySource;
import com.soubhagya.systivex.twin.AbstractPostgresIntegrationTest;
import com.soubhagya.systivex.twin.api.CreateSystemEntityRequest;
import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import com.soubhagya.systivex.twin.repository.SystemRelationshipRepository;
import com.soubhagya.systivex.twin.service.TwinService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Sync behaviour against throwaway PostgreSQL: full graph creation,
 * idempotent re-sync, manual-row preservation, ownership conflicts with
 * full rollback, and fail-closed invalid roots.
 */
@SpringBootTest
class TwinSyncServiceTest extends AbstractPostgresIntegrationTest {

    @Autowired private TwinSyncService syncService;
    @Autowired private TwinService twinService;
    @Autowired private SystemEntityRepository entities;
    @Autowired private SystemRelationshipRepository relationships;
    @Autowired private TelemetryFactWriter factWriter;
    @Autowired private PlatformTransactionManager transactionManager;

    private Path realRoot;

    @BeforeEach
    void resolveRealRoot() {
        realRoot = Path.of("").toAbsolutePath().resolve("target-services");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.isDirectory(realRoot), "real target-services tree not present");
    }

    @BeforeEach
    void cleanDatabase() {
        relationships.deleteAll();
        entities.deleteAll();
    }

    @Test
    void emptyTwinSyncProducesExpectedGraph() {
        SyncResult result = syncService.synchronize(realRoot);

        assertThat(result.entitiesCreated()).isEqualTo(15);
        assertThat(result.entitiesUpdated()).isZero();
        assertThat(result.entitiesUnchanged()).isZero();
        assertThat(result.relationshipsCreated()).isEqualTo(18);
        assertThat(result.relationshipsUnchanged()).isZero();
        assertThat(entities.count()).isEqualTo(15);
        assertThat(relationships.count()).isEqualTo(18);
    }

    @Test
    void repeatedSyncIsIdempotent() {
        SyncResult first = syncService.synchronize(realRoot);
        SyncResult second = syncService.synchronize(realRoot);

        assertThat(first.entitiesCreated()).isEqualTo(15);
        assertThat(second.entitiesCreated()).isZero();
        assertThat(second.entitiesUpdated()).isZero();
        assertThat(second.entitiesUnchanged()).isEqualTo(15);
        assertThat(second.relationshipsCreated()).isZero();
        assertThat(second.relationshipsUnchanged()).isEqualTo(18);
        assertThat(entities.count()).isEqualTo(15);
        assertThat(relationships.count()).isEqualTo(18);
    }

    @Test
    void manualRowsSurviveSyncUnchanged() {
        twinService.createEntity(
                new CreateSystemEntityRequest(
                        SystemEntityType.SERVICE,
                        "hand-drawn",
                        "manual:hand-drawn",
                        "dev",
                        Map.of("owner", "operator")));

        SyncResult result = syncService.synchronize(realRoot);

        assertThat(result.entitiesCreated()).isEqualTo(15);
        assertThat(entities.count()).isEqualTo(16);
        assertThat(entities.findByExternalRef("manual:hand-drawn")).isPresent();
        assertThat(
                        entities.findByExternalRef("manual:hand-drawn").orElseThrow().getMetadata())
                .containsEntry("owner", "operator");
    }

    @Test
    void ownershipConflictFailsWithoutPartialWrites() {
        // A manual row squats on an identity the connector is about to claim.
        twinService.createEntity(
                new CreateSystemEntityRequest(
                        SystemEntityType.API, "impostor", "target-service:order-service", "dev", null));

        assertThatThrownBy(() -> syncService.synchronize(realRoot))
                .isInstanceOf(OwnershipConflictException.class)
                .hasMessageContaining("not connector-managed");

        // The transaction rolled back: no connector rows, only the squatter.
        assertThat(entities.count()).isEqualTo(1);
        assertThat(relationships.count()).isZero();
    }

    @Test
    void invalidRootFailsWithoutWrites() {
        assertThatThrownBy(
                        () ->
                                syncService.synchronize(
                                        realRoot.resolve("does-not-exist")))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(entities.count()).isZero();
        assertThat(relationships.count()).isZero();
    }

    @Test
    void syncRefreshPreservesRuntimeCommittedWhilePersistenceContextHeldRow() {
        syncService.synchronize(realRoot);
        String orderRef = "target-service:order-service";
        String originalName = entities.findByExternalRef(orderRef).orElseThrow().getName();

        Map<Integer, TelemetrySource.Snapshot> snapshots = new HashMap<>();
        snapshots.put(8081, new TelemetrySource.Snapshot(
                "{\"status\":\"UP\"}", "http_server_requests_seconds_count 9\n"));
        snapshots.put(8082, new TelemetrySource.Snapshot(
                "{\"status\":\"UP\"}",
                "checkout_success_total 2\ncheckout_failure_total 1\n"));
        snapshots.put(8083, new TelemetrySource.Snapshot(
                "{\"status\":\"UP\"}",
                "payment_authorization_success_total 5\npayment_authorization_declined_total 0\n"));
        snapshots.put(8084, new TelemetrySource.Snapshot(
                "{\"status\":\"UP\"}",
                "inventory_reservation_success_total 4\ninventory_reservation_rejected_total 1\n"));
        TelemetryObservationService observation = new TelemetryObservationService(
                entities, port -> snapshots.get(port), factWriter);

        TransactionTemplate txTemplate = new TransactionTemplate(transactionManager);
        AtomicReference<String> observedAt = new AtomicReference<>();
        txTemplate.executeWithoutResult(status -> {
            // This persistence context now holds a stale copy of the row.
            SystemEntity staleHolder = entities.findByExternalRef(orderRef).orElseThrow();
            assertThat(staleHolder.getMetadata())
                    .doesNotContainKey(TelemetryConnector.RUNTIME_KEY);

            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<ObservationReceipt> concurrent = pool.submit(observation::observe);
                observedAt.set(concurrent.get(30, TimeUnit.SECONDS).observedAt().toString());
                Future<?> rename = pool.submit(() -> {
                    new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                        SystemEntity row = entities.findByExternalRef(orderRef).orElseThrow();
                        row.setName("stale-name");
                        entities.save(row);
                    });
                    return null;
                });
                rename.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("concurrent commit failed", e);
            } finally {
                pool.shutdownNow();
            }

            // Still stale in this context until sync refreshes it.
            assertThat(staleHolder.getMetadata())
                    .doesNotContainKey(TelemetryConnector.RUNTIME_KEY);

            SyncResult result = syncService.synchronize(realRoot);

            assertThat(result.entitiesUpdated()).isEqualTo(1);
            assertThat(result.entitiesUnchanged()).isEqualTo(14);
            assertThat(staleHolder.getName()).isEqualTo(originalName);
            assertThat(staleHolder.getMetadata()).containsKey(TelemetryConnector.RUNTIME_KEY);
            @SuppressWarnings("unchecked")
            Map<String, Object> runtime =
                    (Map<String, Object>) staleHolder.getMetadata()
                            .get(TelemetryConnector.RUNTIME_KEY);
            assertThat(String.valueOf(runtime.get("observedAt"))).isEqualTo(observedAt.get());
        });
    }
}
