package com.soubhagya.systivex.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.soubhagya.systivex.observation.OwnershipConflictException;
import com.soubhagya.systivex.observation.SyncResult;
import com.soubhagya.systivex.observation.TwinSyncService;
import com.soubhagya.systivex.twin.AbstractPostgresIntegrationTest;
import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import com.soubhagya.systivex.twin.repository.SystemRelationshipRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Issue #64: telemetry HTTP collection must happen outside the JPA write
 * transaction, and the single writer transaction must lock (in ascending
 * externalRef order) and revalidate captured identities before mutating.
 * Uses real PostgreSQL via Testcontainers and latch/barrier rendezvous —
 * no sleeps — for every concurrency scenario.
 */
@SpringBootTest
class TelemetryTransactionRefactorTest extends AbstractPostgresIntegrationTest {

    private static final String GATEWAY = "target-service:gateway-service";
    private static final String INVENTORY = "target-service:inventory-service";
    private static final String ORDER = "target-service:order-service";
    private static final String PAYMENT = "target-service:payment-service";
    private static final List<String> SERVICES = List.of(GATEWAY, INVENTORY, ORDER, PAYMENT);

    @Autowired private TwinSyncService syncService;
    @Autowired private SystemEntityRepository entities;
    @Autowired private SystemRelationshipRepository relationships;
    @Autowired private TelemetryFactWriter factWriter;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private DataSource dataSource;

    private TransactionTemplate txTemplate;
    private Path realRoot;
    private final Map<Integer, TelemetrySource.Snapshot> snapshots = new HashMap<>();

    private TelemetryObservationService service() {
        return service(port -> snapshots.get(port));
    }

    private TelemetryObservationService service(TelemetrySource source) {
        return new TelemetryObservationService(entities, source, factWriter);
    }

    @BeforeEach
    void setUp() {
        txTemplate = new TransactionTemplate(transactionManager);
        realRoot = Path.of("").toAbsolutePath().resolve("target-services");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.isDirectory(realRoot), "real target-services tree not present");
        relationships.deleteAll();
        entities.deleteAll();
        snapshots.clear();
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
        syncService.synchronize(realRoot);
    }

    @Test
    void collectionRunsOutsideAnyTransactionAndPerformsZeroWrites() {
        List<Boolean> txActiveDuringFetch = Collections.synchronizedList(new ArrayList<>());
        TelemetrySource source = port -> {
            txActiveDuringFetch.add(TransactionSynchronizationManager.isActualTransactionActive());
            // Collection phase must not have written anything yet.
            assertThat(entities.findAll())
                    .noneMatch(e -> e.getMetadata() != null
                            && e.getMetadata().containsKey(TelemetryConnector.RUNTIME_KEY));
            return snapshots.get(port);
        };

        ObservationReceipt receipt = service(source).observe();

        assertThat(receipt.servicesProcessed()).isEqualTo(4);
        assertThat(txActiveDuringFetch).hasSize(4).containsOnly(false);
        assertThat(receipt.factsUpdated()).isEqualTo(4);
        assertAllHaveRuntime();
    }

    @Test
    void portChangeDuringCollectionRollsBackEverything() {
        AtomicBoolean mutated = new AtomicBoolean();
        TelemetrySource source = port -> {
            if (mutated.compareAndSet(false, true)) {
                txTemplate.executeWithoutResult(status -> {
                    SystemEntity payment = entities.findByExternalRef(PAYMENT).orElseThrow();
                    Map<String, Object> metadata = new HashMap<>(payment.getMetadata());
                    metadata.put("port", 9999);
                    payment.setMetadata(metadata);
                    entities.save(payment);
                });
            }
            return snapshots.get(port);
        };

        assertThatThrownBy(() -> service(source).observe())
                .isInstanceOf(OwnershipConflictException.class)
                .hasMessageContaining("port changed");
        assertNoRuntimeAnywhere();
    }

    @Test
    void ownershipChangeDuringCollectionRollsBackEverything() {
        AtomicBoolean mutated = new AtomicBoolean();
        TelemetrySource source = port -> {
            if (mutated.compareAndSet(false, true)) {
                txTemplate.executeWithoutResult(status -> {
                    SystemEntity order = entities.findByExternalRef(ORDER).orElseThrow();
                    Map<String, Object> metadata = new HashMap<>(order.getMetadata());
                    metadata.put("managedBy", "manual-team");
                    order.setMetadata(metadata);
                    entities.save(order);
                });
            }
            return snapshots.get(port);
        };

        assertThatThrownBy(() -> service(source).observe())
                .isInstanceOf(OwnershipConflictException.class)
                .hasMessageContaining("no longer connector-managed");
        assertNoRuntimeAnywhere();
    }

    @Test
    void deletionAndRecreationDuringCollectionRollsBackWithUuidMismatch() {
        AtomicBoolean mutated = new AtomicBoolean();
        TelemetrySource source = port -> {
            if (mutated.compareAndSet(false, true)) {
                txTemplate.executeWithoutResult(status -> {
                    SystemEntity old = entities.findByExternalRef(INVENTORY).orElseThrow();
                    SystemEntityType type = old.getType();
                    String name = old.getName();
                    String environment = old.getEnvironment();
                    Map<String, Object> metadata = new HashMap<>(old.getMetadata());
                    entities.delete(old);
                    entities.flush();
                    entities.saveAndFlush(
                            new SystemEntity(type, name, INVENTORY, environment, metadata));
                });
            }
            return snapshots.get(port);
        };

        assertThatThrownBy(() -> service(source).observe())
                .isInstanceOf(OwnershipConflictException.class)
                .hasMessageContaining("UUID mismatch");
        assertThat(entities.findByExternalRef(INVENTORY)).isPresent();
        assertNoRuntimeAnywhere();
    }

    @Test
    void heldRowLockBeyondTimeoutFailsBoundedWithRollbackAndNoReceipt() throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService holderPool = Executors.newSingleThreadExecutor();
        ExecutorService observerPool = Executors.newSingleThreadExecutor();
        Future<?> holder = holderPool.submit(() -> {
            txTemplate.executeWithoutResult(status -> {
                entities.findByExternalRefForUpdate(ORDER).orElseThrow();
                locked.countDown();
                awaitQuietly(release);
            });
            return null;
        });
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            long startedNanos = System.nanoTime();
            Future<ObservationReceipt> attempt = observerPool.submit(() -> service().observe());

            assertThatThrownBy(() -> attempt.get(20, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .satisfies(e -> assertLockTimeoutCause((ExecutionException) e));
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
            // The configured bound is 3,000 ms per lock attempt: prove the attempt
            // really waited on the held lock (>= 2,500 ms) and that the failure was
            // bounded (<= 10 s, generous for CI) rather than hanging or timing out late.
            assertThat(elapsedMillis).isBetween(2_500L, 10_000L);
        } finally {
            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
            holderPool.shutdownNow();
            observerPool.shutdownNow();
        }
        assertNoRuntimeAnywhere();
    }

    @Test
    void concurrentObserversSerializeWithoutDeadlock() throws Exception {
        CyclicBarrier rendezvous = new CyclicBarrier(2);
        TelemetrySource source = port -> {
            try {
                rendezvous.await(15, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("collection rendezvous failed", e);
            }
            return snapshots.get(port);
        };

        ExecutorService pool = Executors.newFixedThreadPool(2);
        ObservationReceipt first;
        ObservationReceipt second;
        try {
            Future<ObservationReceipt> a = pool.submit(() -> service(source).observe());
            Future<ObservationReceipt> b = pool.submit(() -> service(source).observe());
            first = a.get(60, TimeUnit.SECONDS);
            second = b.get(60, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(first.servicesProcessed()).isEqualTo(4);
        assertThat(second.servicesProcessed()).isEqualTo(4);
        // Identical facts: one writer updates, the other observes unchanged.
        assertThat(first.factsUpdated() + second.factsUpdated()).isEqualTo(4);
        assertThat(first.factsUnchanged() + second.factsUnchanged()).isEqualTo(4);
        assertAllHaveRuntime();
    }

    @Test
    void syncDuringCollectionDoesNotDeadlockOrLoseRuntime() throws Exception {
        CountDownLatch collecting = new CountDownLatch(1);
        CountDownLatch releaseCollection = new CountDownLatch(1);
        AtomicBoolean firstFetch = new AtomicBoolean(true);
        TelemetrySource source = port -> {
            if (firstFetch.compareAndSet(true, false)) {
                collecting.countDown();
                awaitQuietly(releaseCollection);
            }
            return snapshots.get(port);
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<ObservationReceipt> observation = pool.submit(() -> service(source).observe());
            assertThat(collecting.await(10, TimeUnit.SECONDS)).isTrue();

            // A full sync runs while telemetry collection is in flight.
            SyncResult sync = syncService.synchronize(realRoot);
            assertThat(sync.entitiesCreated()).isZero();
            assertThat(sync.entitiesUpdated()).isZero();
            assertThat(sync.entitiesUnchanged()).isEqualTo(15);

            releaseCollection.countDown();
            ObservationReceipt receipt = observation.get(30, TimeUnit.SECONDS);
            assertThat(receipt.servicesProcessed()).isEqualTo(4);
            assertThat(receipt.factsUpdated()).isEqualTo(4);
        } finally {
            releaseCollection.countDown();
            pool.shutdownNow();
        }
        assertAllHaveRuntime();
    }

    @Test
    void writerAndSyncCompeteForSameRowLocksWithoutDeadlock() throws Exception {
        CountDownLatch holderLocked = new CountDownLatch(1);
        CountDownLatch releaseHolder = new CountDownLatch(1);
        ExecutorService holderPool = Executors.newSingleThreadExecutor();
        ExecutorService contenderPool = Executors.newFixedThreadPool(2);
        Future<?> holder = holderPool.submit(() -> {
            txTemplate.executeWithoutResult(status -> {
                entities.findByExternalRefForUpdate(GATEWAY).orElseThrow();
                holderLocked.countDown();
                awaitQuietly(releaseHolder);
            });
            return null;
        });
        ObservationReceipt receipt;
        CountDownLatch collecting = new CountDownLatch(1);
        CountDownLatch releaseCollection = new CountDownLatch(1);
        AtomicBoolean firstFetch = new AtomicBoolean(true);
        TelemetrySource blockingSource = port -> {
            if (firstFetch.compareAndSet(true, false)) {
                collecting.countDown();
                awaitQuietly(releaseCollection);
            }
            return snapshots.get(port);
        };
        try {
            assertThat(holderLocked.await(10, TimeUnit.SECONDS)).isTrue();

            // Start the observer first and park it inside collection (no row
            // locks held yet). This absorbs all warmup latency before either
            // contender's 3s lock-timeout clock starts.
            Future<ObservationReceipt> observationAttempt =
                    contenderPool.submit(() -> service(blockingSource).observe());
            assertThat(collecting.await(10, TimeUnit.SECONDS)).isTrue();

            // Sync runs next: it locks rows ahead of GATEWAY in ascending
            // externalRef order, then blocks on GATEWAY held above.
            Future<SyncResult> syncAttempt =
                    contenderPool.submit(() -> syncService.synchronize(realRoot));
            awaitLockWaiters(1);

            // Let collection finish: the writer then blocks on the same
            // GATEWAY row as its first lock.
            releaseCollection.countDown();
            awaitLockWaiters(2);

            // Both writers are genuinely queued on PostgreSQL row locks.
            assertThat(syncAttempt.isDone()).isFalse();
            assertThat(observationAttempt.isDone()).isFalse();

            releaseHolder.countDown();

            receipt = observationAttempt.get(30, TimeUnit.SECONDS);
            assertThat(receipt.servicesProcessed()).isEqualTo(4);
            assertThat(receipt.factsUpdated()).isEqualTo(4);

            SyncResult sync = syncAttempt.get(30, TimeUnit.SECONDS);
            assertThat(sync.entitiesCreated()).isZero();
            assertThat(sync.entitiesUpdated()).isZero();
            assertThat(sync.entitiesUnchanged()).isEqualTo(15);
            assertThat(sync.relationshipsCreated()).isZero();
            assertThat(sync.relationshipsUnchanged()).isEqualTo(18);

            holder.get(10, TimeUnit.SECONDS);
        } finally {
            releaseHolder.countDown();
            holderPool.shutdownNow();
            contenderPool.shutdownNow();
        }

        assertAllHaveRuntime();
        SystemEntity order = entities.findByExternalRef(ORDER).orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> runtime =
                (Map<String, Object>) order.getMetadata().get(TelemetryConnector.RUNTIME_KEY);
        assertThat(String.valueOf(runtime.get("observedAt")))
                .isEqualTo(receipt.observedAt().toString());
    }

    @Test
    void writerRefreshesStalePersistenceContextInstanceBeforeComparing() {
        Map<String, Boolean> changed = txTemplate.execute(status -> {
            SystemEntity gateway = entities.findByExternalRef(GATEWAY).orElseThrow();
            assertThat(gateway.getMetadata())
                    .doesNotContainKey(TelemetryConnector.RUNTIME_KEY);
            CapturedServiceIdentity identity = CapturedServiceIdentity.from(gateway, 8081);

            // A concurrent observation commits identical gateway facts while
            // this persistence context already holds the gateway row.
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<ObservationReceipt> concurrent = pool.submit(() -> service().observe());
                assertThat(concurrent.get(30, TimeUnit.SECONDS).factsUpdated()).isEqualTo(4);
            } catch (Exception e) {
                throw new IllegalStateException("concurrent observation failed", e);
            } finally {
                pool.shutdownNow();
            }

            // The in-context instance is still stale (no runtime key)...
            assertThat(gateway.getMetadata())
                    .doesNotContainKey(TelemetryConnector.RUNTIME_KEY);

            ObservedServiceFacts facts = new ObservedServiceFacts(
                    GATEWAY, 8081, "UP", true, Map.of(), List.of());
            Map<String, Boolean> result =
                    factWriter.write(List.of(identity), List.of(facts), Instant.now());

            // ...but after refresh + apply the exact instance carries runtime,
            // and the refreshed comparison correctly reports "unchanged".
            assertThat(gateway.getMetadata()).containsKey(TelemetryConnector.RUNTIME_KEY);
            return result;
        });

        assertThat(changed.get(GATEWAY)).isFalse();
    }

    private void assertLockTimeoutCause(ExecutionException e) {
        Throwable cause = e.getCause();
        StringBuilder chain = new StringBuilder();
        PSQLException sqlException = null;
        while (cause != null) {
            chain.append(cause.getClass().getName()).append(": ").append(cause.getMessage()).append(" | ");
            if (cause instanceof PSQLException psqlException) {
                sqlException = psqlException;
            }
            cause = cause.getCause();
        }
        assertThat((Throwable) sqlException)
                .describedAs("expected PostgreSQL lock-timeout (SQLState 55P03) in cause chain: %s", chain)
                .isNotNull();
        assertThat(sqlException.getSQLState()).isEqualTo("55P03");
    }

    private void assertAllHaveRuntime() {
        for (String ref : SERVICES) {
            SystemEntity entity = entities.findByExternalRef(ref).orElseThrow();
            assertThat(entity.getMetadata())
                    .describedAs("%s should carry runtime evidence", ref)
                    .containsKey(TelemetryConnector.RUNTIME_KEY);
        }
    }

    private void assertNoRuntimeAnywhere() {
        assertThat(entities.findAll())
                .noneMatch(e -> e.getMetadata() != null
                        && e.getMetadata().containsKey(TelemetryConnector.RUNTIME_KEY));
    }

    private void awaitLockWaiters(int expectedWaiters) throws Exception {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadlineNanos) {
            if (countLockWaiters() >= expectedWaiters) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError(
                "expected at least " + expectedWaiters + " queued row-lock waiters");
    }

    private int countLockWaiters() {
        // Contending row-lock waits surface in pg_locks as ungranted
        // transactionid ShareLock waits on the lock holder's transaction id
        // (and, for a waiter queued behind another waiter, as tuple locks).
        String sql =
                "select count(*) from pg_locks where not granted "
                        + "and locktype in ('transactionid', 'tuple')";
        try (Connection connection = dataSource.getConnection();
                var statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        } catch (SQLException e) {
            throw new IllegalStateException("failed to count queued lock waiters", e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
