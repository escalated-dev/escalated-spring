package dev.escalated.repositories;

import dev.escalated.models.TwoFactor;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface TwoFactorRepository extends JpaRepository<TwoFactor, Long> {

    Optional<TwoFactor> findByAgentId(Long agentId);

    /** Row lock until the transaction ends. An instance the session already holds keeps its old values. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<TwoFactor> findForUpdateByAgentId(Long agentId);

    /**
     * Records {@code step} as the last accepted time step, only when it is later than the one
     * recorded: 1 when it was, 0 when a concurrent request got there first.
     */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.lastUsedStep = :step WHERE t.id = :id"
            + " AND (t.lastUsedStep IS NULL OR t.lastUsedStep < :step)")
    int consumeStep(@Param("id") Long id, @Param("step") Long step);

    /**
     * Replaces the recovery codes, only while they are still the ones {@code read}: 1 when they
     * were, 0 when another request changed them or removed the enrolment.
     */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.recoveryCodes = :next WHERE t.id = :id AND t.recoveryCodes = :read")
    int replaceRecoveryCodes(@Param("id") Long id, @Param("read") String read, @Param("next") String next);
}
