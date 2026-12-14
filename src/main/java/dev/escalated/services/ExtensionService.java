package dev.escalated.services;

import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.mcp.McpSettings;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.ApiToken;
import dev.escalated.models.ExtensionCode;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ApiTokenRepository;
import dev.escalated.repositories.ExtensionCodeRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ExtensionService {
    public static final String KIND = "browser_extension";
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ExtensionCodeRepository codes;
    private final AgentProfileRepository agents;
    private final ApiTokenRepository tokens;
    private final ApiTokenService apiTokens;

    public ExtensionService(ExtensionCodeRepository codes, AgentProfileRepository agents,
                            ApiTokenRepository tokens, ApiTokenService apiTokens) {
        this.codes = codes;
        this.agents = agents;
        this.tokens = tokens;
        this.apiTokens = apiTokens;
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String digest(String value) {
        return HexFormat.of().formatHex(hash(value));
    }

    public static boolean staff(AgentProfile agent) {
        return agent != null && agent.isActive() && (agent.isAgent() || agent.isAdmin());
    }

    public ApiToken current(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        return tokens.findByTokenHash(digest(authorization.substring(7)))
                .filter(t -> !t.isExpired() && !McpSettings.TOKEN_KIND.equals(t.getKind()) && staff(t.getAgent()))
                .orElse(null);
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public String issue(AgentProfile agent, String callback, String challenge, String name) {
        codes.prune(Instant.now().minusSeconds(60));
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String code = HexFormat.of().formatHex(bytes);
        codes.save(new ExtensionCode(digest(code), agent.getId(), callback, challenge, name));
        return code;
    }

    @Transactional(transactionManager = EscalatedTransactionManagers.ESCALATED)
    public Map<String, Object> exchange(String code, String verifier, String callback) {
        // Commit the claim even if verification fails. A concurrent retry sees the issued token.
        String key = digest(code);
        int claimed = codes.claim(key);
        ExtensionCode row = codes.findById(key).orElse(null);
        if (row == null) {
            return null;
        }
        if (claimed == 0) {
            if (row.getIssuedTokenId() != null) {
                tokens.findById(row.getIssuedTokenId()).filter(t -> KIND.equals(t.getKind())).ifPresent(tokens::delete);
            }
            return null;
        }
        if (!row.getExpiresAt().isAfter(Instant.now()) || !row.getRedirectUri().equals(callback)
                || !verifier.matches("[A-Za-z0-9._~-]{43,128}")) {
            return null;
        }
        byte[] actual = Base64.getUrlEncoder().withoutPadding().encode(hash(verifier));
        AgentProfile owner = agents.findById(row.getAgentId()).orElse(null);
        if (!MessageDigest.isEqual(actual, row.getChallenge().getBytes(StandardCharsets.US_ASCII)) || !staff(owner)) {
            return null;
        }

        String name = "Browser extension" + (row.getClientName().isEmpty() ? "" : " (" + row.getClientName() + ")");
        var created = apiTokens.createToken(name, owner.getId(), "[\"agent\"]", null, KIND);
        ApiToken token = (ApiToken) created.get("token");
        token.setExtensionId(row.getExtensionId());
        row.setIssuedTokenId(token.getId());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("token", created.get("plainTextToken"));
        body.put("token_type", "Bearer");
        body.put("expires_at", token.getExpiresAt());
        body.put("user", Map.of("id", owner.getId(), "name", owner.getName(), "email", owner.getEmail()));
        return body;
    }
}
