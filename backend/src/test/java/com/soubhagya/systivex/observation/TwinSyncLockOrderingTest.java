package com.soubhagya.systivex.observation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import com.soubhagya.systivex.twin.repository.SystemEntityRepository;
import com.soubhagya.systivex.twin.repository.SystemRelationshipRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

/**
 * Issue #64 unit proof (no database, no Docker): twin synchronization must
 * lock existing rows in ascending externalRef order — never scanner
 * discovery order — refresh every locked instance under a pessimistic
 * write lock, and only then mutate the exact locked instances.
 */
class TwinSyncLockOrderingTest {

    @Test
    void locksExistingRowsInAscendingExternalRefOrderAndRefreshesBeforeMutation()
            throws Exception {
        // Discovery arrives in reverse ref order; lock order must not follow it.
        Map<String, Object> metadataA = Map.of("managedBy", "repository-connector", "port", 9001);
        Map<String, Object> metadataB = Map.of("managedBy", "repository-connector", "port", 9002);
        Map<String, Object> metadataC = Map.of("managedBy", "repository-connector", "port", 9003);
        SystemEntity existingA =
                new SystemEntity(SystemEntityType.SERVICE, "a-old", "svc:a", "dev",
                        new HashMap<>(metadataA));
        SystemEntity existingB =
                new SystemEntity(SystemEntityType.SERVICE, "b-old", "svc:b", "dev",
                        new HashMap<>(metadataB));
        SystemEntity existingC =
                new SystemEntity(SystemEntityType.SERVICE, "c-old", "svc:c", "dev",
                        new HashMap<>(metadataC));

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

        EntityManager entityManager = mock(EntityManager.class);
        when(entityManager.createNativeQuery(any(String.class)))
                .thenReturn(mock(jakarta.persistence.Query.class));

        TargetRepositoryScanner scanner = mock(TargetRepositoryScanner.class);
        when(scanner.scan(any(Path.class)))
                .thenReturn(new DiscoveryResult(
                        List.of(
                                new DiscoveredEntity(SystemEntityType.SERVICE, "c", "svc:c", "dev", metadataC),
                                new DiscoveredEntity(SystemEntityType.SERVICE, "b", "svc:b", "dev", metadataB),
                                new DiscoveredEntity(SystemEntityType.SERVICE, "a", "svc:a", "dev", metadataA)),
                        List.of()));

        TwinSyncService service = new TwinSyncService(
                scanner, entityRepo, mock(SystemRelationshipRepository.class));
        Field entityManagerField = TwinSyncService.class.getDeclaredField("entityManager");
        entityManagerField.setAccessible(true);
        entityManagerField.set(service, entityManager);

        SyncResult result = service.synchronize(Path.of("mocked-scanner-root"));

        assertThat(lockOrder).containsExactly("svc:a", "svc:b", "svc:c");
        assertThat(result.entitiesUpdated()).isEqualTo(3);
        // The exact locked instances are the ones refreshed and updated.
        assertThat(existingA.getName()).isEqualTo("a");
        assertThat(existingB.getName()).isEqualTo("b");
        assertThat(existingC.getName()).isEqualTo("c");

        Map<String, Object> hints = Map.of("jakarta.persistence.lock.timeout", 3000);
        InOrder inOrder = inOrder(entityRepo, entityManager);
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:a");
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:b");
        inOrder.verify(entityRepo).findByExternalRefForUpdate("svc:c");
        inOrder.verify(entityManager).refresh(existingA, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityManager).refresh(existingB, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityManager).refresh(existingC, LockModeType.PESSIMISTIC_WRITE, hints);
        inOrder.verify(entityRepo).save(existingC);
        inOrder.verify(entityRepo).save(existingB);
        inOrder.verify(entityRepo).save(existingA);
    }
}
