package dev.escalated.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Locale;
import java.util.Properties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.MessageSource;

class MessageSourceConfigTest {

    @ParameterizedTest
    @ValueSource(strings = {"ar", "de", "en", "es", "fr", "it", "ja", "ko", "nl", "pl", "pt-BR", "ru", "tr", "zh-CN"})
    void everyBundledLocaleAnswersInItsOwnWords(String tag) throws Exception {
        Properties bundle = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/META-INF/escalated/locale/messages_" + tag + ".properties")) {
            bundle.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        }
        String key = bundle.stringPropertyNames().stream().sorted().findFirst().orElseThrow();
        MessageSource messages = new MessageSourceConfig().messageSource();

        assertThat(messages.getMessage(key, null, Locale.forLanguageTag(tag))).isNotEqualTo(key)
                .isEqualTo(new java.text.MessageFormat(bundle.getProperty(key)).format(null));
    }

    @ParameterizedTest
    @CsvSource({"zh-Hans-CN,zh-CN", "pt-BR-abnt1990,pt-BR", "pt-BR-u-nu-latn,pt-BR"})
    void aMoreSpecificLocaleGetsTheBundleOfItsRegion(String tag, String bundled) {
        MessageSource messages = new MessageSourceConfig().messageSource();

        assertThat(messages.getMessage("nav.admin", null, Locale.forLanguageTag(tag)))
                .isNotEqualTo("nav.admin")
                .isEqualTo(messages.getMessage("nav.admin", null, Locale.forLanguageTag(bundled)));
    }
}
