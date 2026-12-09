package com.soubhagya.systivex.telemetry;

import com.soubhagya.systivex.twin.model.SystemEntity;
import com.soubhagya.systivex.twin.model.SystemEntityType;
import java.util.UUID;

/**
 * Immutable snapshot of a connector-managed service's identity, captured
 * before telemetry collection (outside any write transaction) and
 * revalidated against the locked database row before the writer mutates it.
 *
 * <p>The writer never trusts a mutable {@link SystemEntity} as an identity
 * snapshot: this record freezes the UUID, external reference, type,
 * ownership marker, and collection port at capture time so that a deletion,
 * recreation, ownership change, or port change that happens during HTTP
 * collection is detected after the pessimistic lock is acquired and the
 * whole write transaction rolls back.
 */
public record CapturedServiceIdentity(
        UUID id,
        String externalRef,
        SystemEntityType systemEntityType,
        String managedBy,
        int port) {

    /**
     * Captures the identity of {@code entity} using the already-validated
     * collection {@code port} for that entity.
     */
    public static CapturedServiceIdentity from(SystemEntity entity, int port) {
        Object marker =
                entity.getMetadata() == null ? null : entity.getMetadata().get("managedBy");
        return new CapturedServiceIdentity(
                entity.getId(),
                entity.getExternalRef(),
                entity.getType(),
                marker == null ? null : String.valueOf(marker),
                port);
    }
}
