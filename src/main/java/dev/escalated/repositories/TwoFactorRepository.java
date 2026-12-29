package dev.escalated.repositories;

import dev.escalated.models.TwoFactor;
import jakarta.persistence.LockModeType;
import java.time.Instant;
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

    /** The enrolment, locked to the end of the transaction, or nothing once it is deleted. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM TwoFactor t WHERE t.id = :id")
    Optional<TwoFactor> lockById(@Param("id") Long id);

    /**
     * Records {@code step} as the last accepted time step, only when it is later than the one
     * recorded: 1 when it was, 0 when a concurrent request got there first.
     */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.lastUsedStep = :step, t.updatedAt = :now WHERE t.id = :id"
            + " AND (t.lastUsedStep IS NULL OR t.lastUsedStep < :step)")
    int consumeStep(@Param("id") Long id, @Param("step") Long step, @Param("now") Instant now);

    /** Replaces the recovery codes. */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.recoveryCodes = :codes, t.updatedAt = :now WHERE t.id = :id")
    int writeRecoveryCodes(@Param("id") Long id, @Param("codes") String codes, @Param("now") Instant now);

    /** Makes it a new pending enrolment, with no code used yet. */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.secret = :secret, t.recoveryCodes = :codes, t.confirmedAt = NULL,"
            + " t.lastUsedStep = NULL, t.updatedAt = :now WHERE t.id = :id")
    int restart(@Param("id") Long id, @Param("secret") String secret, @Param("codes") String codes,
                @Param("now") Instant now);

    /** Confirms a pending enrolment: 1, or 0 when there is none. */
    @Modifying
    @Query("UPDATE TwoFactor t SET t.confirmedAt = :now, t.updatedAt = :now"
            + " WHERE t.id = :id AND t.confirmedAt IS NULL")
    int confirm(@Param("id") Long id, @Param("now") Instant now);

    /** Like {@code consumeStep} with a time, at this moment. */
    default int consumeStep(Long id, Long step) {
        return consumeStep(id, step, Instant.now());
    }
}
