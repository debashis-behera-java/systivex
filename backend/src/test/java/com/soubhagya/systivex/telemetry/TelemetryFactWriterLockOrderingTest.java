package com.soubhagya.systivex.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.lang.reflect.Field;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Issue #64 unit proof (no database, no Docker): the telemetry fact writer
 * must acquire every row lock — in ascending externalRef order — and
 * refresh every locked instance before any entity is mutated or saved,
 * even when identities and facts arrive in reverse order.
 */
class TelemetryFactWriterLockOrderingTest {

    @Test
    void locksAndRefreshesEveryRowBeforeAnySave() throws Exception {
        Instant now = Instant.parse("2026-12-09T00:00:00Z");
        UUID idA = UUID.randomUUID();
        UUID idB = UUID.randomUUID();
        UUID idC = UUID.randomUUID();
        SystemEntity existingA = entityWithId(idA, "svc:a", 9001);
        SystemEntity existingB = entityWithId(idB, "svc:b", 9002);
        SystemEntity existingC = entityWithId(idC, "svc:c", 9003);

        List<String> lockOrder = new ArrayList<>();
        SystemEntityRepository entityRepo = mock(SystemEntityRepository.class);
        when(entityRepo.findByExternalRefForUpdate(any(String.class)))
                .thenAnswer(invocation -> {
                    String ref = invocation.getArgument(0);
                    lockOrder.add(ref);
                    return switch (ref) {
                        case "svc:a" -> Optional.of(existingA);
                        case "svc:b" -> Optional.of(existingB);
                        case "svc:c" -> Optional.of(existingC);
                        default -> Optional.empty();
                    };
                });
        when(entityRepo.save(any(SystemEntity.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        Map<String, Object> hints = Map.of("jakarta.persistence.lock.timeout", 3000);
        EntityManager entityManager = mock(EntityManager.class);
        jakarta.persistence.Query timeoutQuery = mock(jakarta.persistence.Query.class);
        when(entityManager.createNativeQuery(any(String.class))).thenReturn(timeoutQuery);
        // Prove refresh precedes mutation: at refresh time for each entity, its
        // metadata must not yet contain any runtime evidence.
        for (SystemEntity existing : List.of(existingA, existingB, existingC)) {
            doAnswer(invocation -> {
                        SystemEntity refreshed = invocation.getArgument(0);
                        assertThat(refreshed.getMetadata())
                                .describedAs(
                                        "runtime metadata must not be mutated before refresh of %s",
                                        refreshed.getExternalRef())
                                .doesNotContainKey(TelemetryConnector.RUNTIME_KEY);
                        return null;
                    })
                    .when(entityManager)
                    .refresh(existing, LockModeType.PESSIMISTIC_WRITE, hints);
        }

        TelemetryFactWriter writer = new TelemetryFactWriter(entityRepo);
        Field entityManagerField = TelemetryFactWriter.class.getDeclaredField("entityManager");
        entityManagerField.setAccessible(true);
        entityManagerField.set(writer, entityManager);

        // Identities and facts both arrive in reverse ref order.
        List<CapturedServiceIdentity> identities = List.of(
                new CapturedServiceIdentity(idC, "svc:c", SystemEntityType.SERVICE,
                        "repository-connector", 9003),
                new CapturedServiceIdentity(idB, "svc:b", SystemEntityType.SERVICE,
                        "repository-connector", 9002),
                new CapturedServiceIdentity(idA, "svc:a", SystemEntityType.SERVICE,
                        "repository-connector", 9001));
        List<ObservedServiceFacts> facts = List.of(
                new ObservedServiceFacts("svc:c", 9003, "UP", true, Map.of(), List.of()),
                new ObservedServiceFacts("svc:b", 9002, "UP", true, Map.of(), List.of()),
                new ObservedServiceFacts("svc:a", 9001, "UP", true, Map.of(), List.of()));

        Map<String, Boolean> changed = writer.write(identities, facts, now);

        assertThat(lockOrder).containsExactly("svc:a", "svc:b", "svc:c");
        assertThat(changed).containsExactlyInAnyOrderEntriesOf(
                Map.of("svc:a", true, "svc:b", true, "svc:c", true));
        // The exact locked instances are the ones refreshed and mutated.
        for (SystemEntity entity : List.of(existingA, existingB, existingC)) {
            assertThat(entity.getMetadata()).containsKey(TelemetryConnector.RUNTIME_KEY);
            @SuppressWarnings("unchecked")
            Map<String, Object> runtime =
                    (Map<String, Object>) entity.getMetadata().get(TelemetryConnector.RUNTIME_KEY);
            assertThat(String.valueOf(runtime.get("observedAt"))).isEqualTo(now.toString());
        }

        InOrder inOrder = inOrder(entityRepo, entityManager, timeoutQuery);
        inOrder.verify(entityManager).createNativeQuery("SET LOCAL lock_timeout = 3000");
        inOrder.verify(timeoutQuery).executeUpdate();
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:a");
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:b");
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:c");
        inOrder.verify(entityManager).refresh(existingA, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityManager).refresh(existingB, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityManager).refresh(existingC, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityRepo).save(existingA);
        inOrder.verify(entityRepo).save(existingB);
        inOrder.verify(entityRepo).save(existingC);
    }

    private static SystemEntity entityWithId(UUID id, String externalRef, int port)
            throws Exception {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("managedBy", "repository-connector");
        metadata.put("port", port);
        SystemEntity entity =
                new SystemEntity(SystemEntityType.SERVICE, externalRef, externalRef, "dev", metadata);
        Field idField = SystemEntity.class.getDeclaredField("id");
        idField.setAccessible(true);
        idField.set(entity, id);
        return entity;
    }
}
