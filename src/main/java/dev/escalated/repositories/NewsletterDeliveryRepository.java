package dev.escalated.repositories;

import dev.escalated.models.newsletter.NewsletterDelivery;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface NewsletterDeliveryRepository extends JpaRepository<NewsletterDelivery, Long> {

    java.util.Optional<NewsletterDelivery> findByTrackingToken(String trackingToken);

    List<NewsletterDelivery> findByNewsletterIdAndTestFalseOrderByIdDesc(
            Long newsletterId, Pageable pageable);

    List<NewsletterDelivery> findByNewsletterIdAndTestFalseAndStatusOrderByIdDesc(
            Long newsletterId, String status, Pageable pageable);

    long countByNewsletterIdAndStatusIn(Long newsletterId, Collection<String> statuses);

    /** Only of newsletters that are being sent: a paused one keeps its pending deliveries. */
    @Query("""
            SELECT d FROM NewsletterDelivery d
            WHERE d.status = 'pending'
              AND (d.nextAttemptAt IS NULL OR d.nextAttemptAt <= :now)
              AND d.newsletterId IN (SELECT n.id FROM Newsletter n WHERE n.status = 'sending')
            ORDER BY d.id ASC
            """)
    List<NewsletterDelivery> findPendingForDispatch(@Param("now") Instant now, Pageable pageable);

    /**
     * Takes a delivery for this run: 1, or 0 when it no longer meets the conditions of
     * {@link #findPendingForDispatch}, because another run took it or its newsletter was paused.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NewsletterDelivery d
            SET d.status = 'queued', d.claimedAt = :now
            WHERE d.id = :id AND d.status = 'pending'
              AND (d.nextAttemptAt IS NULL OR d.nextAttemptAt <= :now)
              AND d.newsletterId IN (SELECT n.id FROM Newsletter n WHERE n.status = 'sending')
            """)
    int claimPending(@Param("id") Long id, @Param("now") Instant now);

    /** The mail went out. A bounce or complaint that was recorded meanwhile stays. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NewsletterDelivery d
            SET d.status = 'sent', d.sentAt = :now, d.claimedAt = NULL, d.nextAttemptAt = NULL
            WHERE d.id = :id AND d.status IN ('queued', 'pending')
            """)
    int recordSent(@Param("id") Long id, @Param("now") Instant now);

    /** The mail did not go out: {@code status} is pending for another attempt, or failed. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NewsletterDelivery d
            SET d.status = :status, d.attemptCount = :attempts, d.failureReason = :reason,
                d.nextAttemptAt = :nextAttemptAt, d.claimedAt = NULL
            WHERE d.id = :id AND d.status = 'queued'
            """)
    int recordFailedAttempt(@Param("id") Long id, @Param("status") String status, @Param("attempts") short attempts,
            @Param("reason") String reason, @Param("nextAttemptAt") Instant nextAttemptAt);

    @Query("""
            SELECT d FROM NewsletterDelivery d
            WHERE d.newsletterId = :newsletterId
              AND d.status IN ('sent', 'bounced', 'complained', 'failed')
            ORDER BY d.id ASC
            """)
    List<NewsletterDelivery> findFirstTerminalByNewsletter(
            @Param("newsletterId") Long newsletterId, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE NewsletterDelivery d
            SET d.status = 'pending', d.claimedAt = NULL
            WHERE d.status = 'queued' AND d.claimedAt < :cutoff
            """)
    int reclaimStuck(@Param("cutoff") Instant cutoff);
}
