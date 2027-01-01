package dev.escalated.repositories;

import dev.escalated.models.Workflow;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface WorkflowRepository extends JpaRepository<Workflow, Long> {

    List<Workflow> findAllByOrderByPositionAscNameAsc();

    List<Workflow> findByIsActiveTrueOrderByPositionAsc();

    List<Workflow> findByTriggerEventAndIsActiveTrueOrderByPositionAsc(String triggerEvent);

    /**
     * Locks the workflow's row for the rest of the transaction ({@code FOR UPDATE}). A run that
     * has written a log for this workflow holds a share lock on the row until it commits, so this
     * waits for it; a run that writes one afterwards waits for this transaction. Written as SQL
     * so the lock is a full {@code FOR UPDATE} on every database.
     */
    @Query(value = "SELECT id FROM {h-domain}escalated_workflows WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<Long> lockById(@Param("id") Long id);

    /**
     * Reads the workflow under a share lock held to the end of the transaction ({@code FOR SHARE},
     * or {@code FOR UPDATE} on a database without share locks), or nothing once it is deleted. A
     * run takes it before acting on a workflow: it waits for an admin delete in progress
     * ({@link #lockById}) and then finds the workflow gone, and a delete that starts later waits
     * for the run.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT w FROM Workflow w WHERE w.id = :id")
    Optional<Workflow> lockForRun(@Param("id") Long id);
}
