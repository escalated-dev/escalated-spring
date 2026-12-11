package dev.escalated.services.ai;

import dev.escalated.models.AiConnection;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/**
 * The driver for a connection. Both share the {@link AiHttp} transport (the host's bean when it
 * declares one, otherwise {@link JdkAiHttp}) and the memory of models that refuse a temperature.
 */
@Component
public class AiDrivers {

    private final AiDriver openAiCompatible;
    private final AiDriver anthropic;
    private final AiSettings settings;
    private final Environment environment;

    public AiDrivers(ObjectProvider<AiHttp> http, AiSettings settings, Environment environment) {
        this.settings = settings;
        this.environment = environment;
        AiHttp transport = http.getIfAvailable(JdkAiHttp::new);
        Map<String, Instant> noTemperature = new ConcurrentHashMap<>();
        this.openAiCompatible = new OpenAiCompatibleDriver(transport, settings::timeoutSeconds, noTemperature,
                Clock.systemUTC(), this::appUrl, this::appName);
        this.anthropic = new AnthropicDriver(transport, settings::timeoutSeconds, noTemperature, Clock.systemUTC());
    }

    public AiDriver forDriver(String driver) {
        if (AiConnection.DRIVER_ANTHROPIC.equals(driver)) {
            return anthropic;
        }
        if (AiConnection.DRIVER_OPENAI_COMPATIBLE.equals(driver)) {
            return openAiCompatible;
        }
        throw new AiProviderException("Unknown AI driver \"" + driver + "\".");
    }

    /** {@code escalated.ai.app-name}, then {@code spring.application.name}, or "". */
    public String appName() {
        String name = settings.config().getAppName();
        if (name != null && !name.isBlank()) {
            return name.trim();
        }
        String fallback = environment.getProperty("spring.application.name", "");
        return fallback == null ? "" : fallback.trim();
    }

    /** {@code escalated.ai.app-url}, then the URL the current request came in on, or "". */
    public String appUrl() {
        String url = settings.config().getAppUrl();
        if (url != null && !url.isBlank()) {
            return url.trim();
        }
        try {
            return ServletUriComponentsBuilder.fromCurrentContextPath().toUriString();
        } catch (IllegalStateException outsideARequest) {
            return "";
        }
    }
}
