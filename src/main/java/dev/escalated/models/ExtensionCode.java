package dev.escalated.models;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "escalated_extension_codes")
public class ExtensionCode {

    @Id @Column(length = 64) private String digest;
    @Column(name = "agent_id", nullable = false) private Long agentId;
    @Column(name = "redirect_uri", length = 128, nullable = false) private String redirectUri;
    @Column(length = 43, nullable = false) private String challenge;
    @Column(name = "extension_id", length = 32, nullable = false) private String extensionId;
    @Column(name = "client_name", length = 128, nullable = false) private String clientName;
    @Column(name = "expires_at", nullable = false) private Instant expiresAt;
    @Column(nullable = false) private boolean used;
    @Column(name = "issued_token_id") private Long issuedTokenId;

    protected ExtensionCode() {}

    public ExtensionCode(String digest, Long agentId, String redirectUri, String challenge, String clientName) {
        this.digest = digest;
        this.agentId = agentId;
        this.redirectUri = redirectUri;
        this.extensionId = redirectUri.substring(8, 40);
        this.challenge = challenge;
        this.clientName = clientName;
        this.expiresAt = Instant.now().plusSeconds(60);
    }

    public Long getAgentId() { return agentId; }
    public String getRedirectUri() { return redirectUri; }
    public String getExtensionId() { return extensionId; }
    public String getChallenge() { return challenge; }
    public String getClientName() { return clientName; }
    public Instant getExpiresAt() { return expiresAt; }
    public Long getIssuedTokenId() { return issuedTokenId; }
    public void setIssuedTokenId(Long id) { this.issuedTokenId = id; }
}
