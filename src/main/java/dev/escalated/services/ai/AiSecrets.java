package dev.escalated.services.ai;

import dev.escalated.services.GuestAccessKeys;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * Seals AI provider API keys, and the prompts and answers the usage log keeps while
 * {@code ai_log_content} is on (AES-256-GCM, as {@code ImportCredentials}). The key comes from
 * {@link GuestAccessKeys}, so it follows {@code escalated.guest-access.secret}: change that secret and
 * saved API keys must be entered again.
 */
@Component
public class AiSecrets {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] CONTEXT = "escalated-ai-assist".getBytes(StandardCharsets.UTF_8);

    private final SecretKeySpec key;
    private final GuestAccessKeys keys;

    public AiSecrets(GuestAccessKeys keys) {
        this.keys = keys;
        this.key = new SecretKeySpec(keys.derive("ai-assist"), "AES");
    }

    /**
     * Whether a sealed value survives a restart. False while no {@code escalated.guest-access.secret}
     * (or inbound email secret) is set and the key is random for this process only.
     */
    public boolean durable() {
        return keys.configured();
    }

    public String seal(String plain) {
        if (plain == null) {
            return null;
        }
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(CONTEXT);
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + sealed.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(sealed, 0, out, iv.length, sealed.length);
            return Base64.getEncoder().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not encrypt the value.", e);
        }
    }

    /** The plain value, or null when absent, tampered with or sealed under another key. */
    public String open(String sealed) {
        if (sealed == null || sealed.isEmpty()) {
            return null;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(sealed);
            if (raw.length < 13) {
                return null;
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, raw, 0, 12));
            cipher.updateAAD(CONTEXT);
            return new String(cipher.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return null;
        }
    }
}
