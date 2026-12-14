package dev.escalated.repositories;

import dev.escalated.models.ExtensionCode;
import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface ExtensionCodeRepository extends JpaRepository<ExtensionCode, String> {
    @Modifying
    @Query("update ExtensionCode c set c.used = true where c.digest = ?1 and c.used = false")
    int claim(String digest);

    @Modifying
    @Query("delete from ExtensionCode c where c.expiresAt < ?1")
    int prune(Instant cutoff);
}
