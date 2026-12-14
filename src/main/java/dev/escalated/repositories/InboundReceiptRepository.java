package dev.escalated.repositories;

import dev.escalated.models.InboundReceipt;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface InboundReceiptRepository extends JpaRepository<InboundReceipt, Long> {
    Optional<InboundReceipt> findByDeliveryKey(String key);
}
