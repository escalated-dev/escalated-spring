package dev.escalated.repositories;

import dev.escalated.models.AiRequest;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AiRequestRepository extends JpaRepository<AiRequest, Long> {

    /** The usage table: the newest 100 requests. */
    List<AiRequest> findTop100ByOrderByIdDesc();
}
