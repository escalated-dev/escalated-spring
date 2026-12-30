package dev.escalated.repositories;

import dev.escalated.models.newsletter.Newsletter;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface NewsletterRepository extends JpaRepository<Newsletter, Long> {

    List<Newsletter> findByStatusInOrderByCreatedAtDesc(Collection<String> statuses);

    List<Newsletter> findByStatusAndScheduledAtLessThanEqual(String status, Instant scheduledAt);

    List<Newsletter> findByStatus(String status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Newsletter n SET n.summarySent = n.summarySent + 1, n.updatedAt = :now WHERE n.id = :id")
    int incrementSummarySent(@Param("id") Long id, @Param("now") Instant now);

    /** Ends or pauses sending. Only these columns, so a mail counted meanwhile stays counted. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Newsletter n SET n.status = :status, n.updatedAt = :now, n.sentAt = COALESCE(n.sentAt, :sentAt) "
            + "WHERE n.id = :id AND n.status = 'sending'")
    int stopSending(@Param("id") Long id, @Param("status") String status, @Param("sentAt") Instant sentAt,
            @Param("now") Instant now);

    /** Locked, so an edit and the start of sending cannot overlap. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT n FROM Newsletter n WHERE n.id = :id")
    Optional<Newsletter> lockById(@Param("id") Long id);
}
