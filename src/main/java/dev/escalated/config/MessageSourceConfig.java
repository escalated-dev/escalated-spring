package dev.escalated.config;

import org.springframework.context.MessageSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.ReloadableResourceBundleMessageSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Wires the helpdesk's {@link MessageSource} so translation strings come from
 * the central <code>escalated-locale</code> repo, whose bundles ship in this jar,
 * with an optional local override layer.
 *
 * <p>Resolution order (first match wins):
 * <ol>
 *   <li><code>classpath:i18n/overrides/messages</code> -- host-app overrides
 *       checked into <code>src/main/resources/i18n/overrides/</code>.</li>
 *   <li><code>classpath:META-INF/escalated/locale/messages</code> -- the
 *       central bundles, shipped in this jar.</li>
 * </ol>
 *
 * <p>The central bundles are at
 * <code>META-INF/escalated/locale/messages_{locale}.properties</code>. This
 * mirrors the convention used by other Escalated host plugins and avoids
 * collisions with the host app's own <code>messages.properties</code>.
 */
@Configuration
public class MessageSourceConfig {

    /**
     * Central basename. The bundles are at
     * <code>META-INF/escalated/locale/messages_{locale}.properties</code>.
     */
    private static final String CENTRAL_BASENAME =
            "classpath:META-INF/escalated/locale/messages";

    /**
     * Local override basename. Drop a <code>messages_{locale}.properties</code>
     * file under <code>src/main/resources/i18n/overrides/</code> in the host
     * app to override individual keys without forking the central bundle.
     */
    private static final String OVERRIDE_BASENAME =
            "classpath:i18n/overrides/messages";

    @Bean
    public MessageSource messageSource() {
        ReloadableResourceBundleMessageSource source =
                new ReloadableResourceBundleMessageSource() {
                    /** The bundles are named by language tag (pt-BR), Spring looks for pt_BR. */
                    @Override
                    protected List<String> calculateFilenamesForLocale(String basename, Locale locale) {
                        List<String> names = new ArrayList<>(super.calculateFilenamesForLocale(basename, locale));
                        if (!locale.getCountry().isEmpty()) {
                            // The region without script, variant and extensions, just before Spring's name for it.
                            String region = basename + "_" + locale.getLanguage();
                            names.add(Math.max(0, names.indexOf(region + "_" + locale.getCountry())),
                                    region + "-" + locale.getCountry());
                            String tagged = basename + "_" + locale.toLanguageTag();
                            if (!names.contains(tagged)) {
                                names.add(0, tagged);
                            }
                        }
                        return names;
                    }
                };
        // Order matters: overrides resolved before the central bundle.
        source.setBasenames(OVERRIDE_BASENAME, CENTRAL_BASENAME);
        source.setDefaultEncoding(StandardCharsets.UTF_8.name());
        source.setFallbackToSystemLocale(false);
        // Cache forever; translations are immutable jar resources.
        source.setCacheSeconds(-1);
        source.setUseCodeAsDefaultMessage(true);
        return source;
    }
}
