package com.soubhagya.systivex.twin.repository;

import com.soubhagya.systivex.twin.model.SystemEntity;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import jakarta.persistence.QueryHint;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;

public interface SystemEntityRepository extends JpaRepository<SystemEntity, UUID> {

    Optional<SystemEntity> findByExternalRef(String externalRef);

    /**
     * Loads the row addressed by {@code externalRef} under a pessimistic
     * write lock, bounded by a 3-second lock timeout.
     *
     * <p>Used by the telemetry fact writer and the twin sync service so
     * both acquire row locks in the same deterministic ascending
     * {@code externalRef} order. The timeout is per lock attempt (a single
     * row acquisition), not a global deadline for an observation run.</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
    @Query("select e from SystemEntity e where e.externalRef = :externalRef")
    Optional<SystemEntity> findByExternalRefForUpdate(@Param("externalRef") String externalRef);
}
