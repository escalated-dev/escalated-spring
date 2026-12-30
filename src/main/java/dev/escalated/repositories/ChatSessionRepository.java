package dev.escalated.repositories;

import dev.escalated.models.ChatSession;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface ChatSessionRepository extends JpaRepository<ChatSession, Long> {

    Optional<ChatSession> findByTicketId(Long ticketId);

    /** Takes a waiting chat for {@code agentId}: 1, or 0 when it is no longer waiting. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE ChatSession s SET s.status = 'active', s.agentId = :agentId, s.acceptedAt = :now, s.updatedAt = :now"
            + " WHERE s.id = :id AND s.status = 'waiting'")
    int claimWaiting(@Param("id") Long id, @Param("agentId") Long agentId, @Param("now") Instant now);

    Optional<ChatSession> findByWidgetTokenHash(String widgetTokenHash);

    List<ChatSession> findByStatusOrderByCreatedAtAsc(String status);

    List<ChatSession> findByAgentIdAndStatusOrderByLastActivityAtDesc(Long agentId, String status);

    @Query("SELECT s FROM ChatSession s WHERE s.status IN ('waiting', 'active') AND s.lastActivityAt <= :cutoff")
    List<ChatSession> findIdleSessions(@Param("cutoff") Instant cutoff);

    @Query("SELECT COUNT(s) FROM ChatSession s WHERE s.status = 'waiting' AND (:deptId IS NULL OR s.departmentId = :deptId)")
    int countWaiting(@Param("deptId") Long deptId);
}
