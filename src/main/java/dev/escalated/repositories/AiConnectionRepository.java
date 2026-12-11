package dev.escalated.repositories;

import dev.escalated.models.AiConnection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AiConnectionRepository extends JpaRepository<AiConnection, Long> {

    List<AiConnection> findAllByOrderByIdAsc();

    Optional<AiConnection> findFirstByActiveTrueOrderByIdAsc();

    Optional<AiConnection> findByIdAndActiveTrue(Long id);

    boolean existsByActiveTrue();
}
