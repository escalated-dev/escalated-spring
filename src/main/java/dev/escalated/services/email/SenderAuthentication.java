package dev.escalated.services.email;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sender-authentication results for an inbound message, and the rule an agent's emailed reply
 * must pass. Ported from escalated-laravel's {@code Mail/SenderAuthentication}.
 *
 * <p>Parsers fill {@code InboundMessage.authentication()} with a {@link Result}: from the SES
 * receipt verdicts ({@link #fromSesReceipt}), or from the first {@code Authentication-Results}
 * header on the message ({@link #fromOrderedHeaders}).
 *
 * <p>Which results count ({@link #evaluate}): SES verdicts always; an
 * {@code Authentication-Results} header only when its authserv-id is on the configured trusted
 * list, so with no list set, header results never pass.
 *
 * <p>The rule: DMARC passes, or SPF and DKIM both pass for domains aligned with the From domain.
 * "Aligned" here is the From domain itself or a subdomain of it, which is how DMARC's relaxed mode
 * treats the common case without needing the public suffix list.
 */
public final class SenderAuthentication {

    public static final String SOURCE_SES = "ses";
    public static final String SOURCE_HEADER = "authentication-results";

    /** What {@link #evaluate} decides. */
    public enum Verdict {
        /** The sender is proven for the From domain. */
        PASS,
        /** The results are trusted but do not prove the sender, or are missing. */
        FAIL,
        /**
         * Header results (Postmark, Mailgun) with no trusted authserv-id configured: nothing says
         * which {@code Authentication-Results} header our own side wrote, so none is trusted.
         */
        NOT_CONFIGURED
    }

    /**
     * Sender-authentication results.
     *
     * @param source {@link #SOURCE_SES} or {@link #SOURCE_HEADER}
     * @param authservId the header's authserv-id, lower-cased (header source only), or null
     * @param spf pass, fail, softfail, neutral, none, ... or null
     * @param spfDomain the smtp.mailfrom (or helo) domain, or null
     * @param dkim pass, fail, ... or null
     * @param dkimDomains the d= domains of passing signatures
     * @param dmarc pass, fail, ... or null
     * @param dmarcDomain header.from, or null
     */
    public record Result(
            String source,
            String authservId,
            String spf,
            String spfDomain,
            String dkim,
            List<String> dkimDomains,
            String dmarc,
            String dmarcDomain) {

        public Result {
            dkimDomains = dkimDomains == null ? List.of() : List.copyOf(dkimDomains);
        }
    }

    private static final Pattern METHOD = Pattern.compile("^([a-z0-9_-]+)\\s*=\\s*([a-z0-9_-]+)(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern PROPERTY = Pattern.compile("([a-z]+\\.[a-z0-9_-]+)\\s*=\\s*(\"[^\"]*\"|[^\\s;]+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DKIM_SIGNATURE_DOMAIN = Pattern.compile("(?:^|;)\\s*d\\s*=\\s*([^;\\s]+)",
            Pattern.CASE_INSENSITIVE);

    private SenderAuthentication() {
    }

    /**
     * Parse one {@code Authentication-Results} header value (RFC 8601).
     *
     * <p>Only pass the first such header on the message: the receiving MTA adds its own at the
     * top, and anything below it came with the message and could have been written by the sender.
     * Even the first one is only trusted once its authserv-id is configured (see
     * {@link #evaluate}), because not every provider adds a header of its own.
     */
    public static Result fromAuthenticationResults(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String[] parts = stripComments(header).split(";", -1);
        String first = parts[0].trim();
        String authservId = first.isEmpty() ? "" : first.split("\\s+")[0].toLowerCase(Locale.ROOT);

        String spf = null;
        String spfDomain = null;
        String dkim = null;
        LinkedHashSet<String> dkimDomains = new LinkedHashSet<>();
        String dmarc = null;
        String dmarcDomain = null;

        for (int i = 1; i < parts.length; i++) {
            Matcher m = METHOD.matcher(parts[i].trim());
            if (!m.matches()) {
                continue;
            }
            String method = m.group(1).toLowerCase(Locale.ROOT);
            String value = m.group(2).toLowerCase(Locale.ROOT);
            Map<String, String> properties = properties(m.group(3));

            if ("spf".equals(method) && spf == null) {
                spf = value;
                spfDomain = domainOf(properties.getOrDefault("smtp.mailfrom", properties.get("smtp.helo")));
            } else if ("dkim".equals(method)) {
                // A message can carry several signatures; any one that passes counts, and its
                // domain is what alignment checks.
                if ("pass".equals(value)) {
                    String domain = domainOf(properties.getOrDefault("header.d", properties.get("header.i")));
                    if (domain != null) {
                        dkimDomains.add(domain);
                    }
                    dkim = "pass";
                } else if (dkim == null) {
                    dkim = value;
                }
            } else if ("dmarc".equals(method) && dmarc == null) {
                dmarc = value;
                dmarcDomain = domainOf(properties.get("header.from"));
            }
        }

        return new Result(SOURCE_HEADER, authservId.isEmpty() ? null : authservId, spf, spfDomain, dkim,
                new ArrayList<>(dkimDomains), dmarc, dmarcDomain);
    }

    /**
     * Build results from an SES receipt ({@code receipt.spfVerdict.status} and so on). SES signs
     * the SNS notification, so these verdicts are trusted.
     *
     * <p>SES reports verdicts without domains. The SPF domain is taken from the envelope sender
     * ({@code mail.source}). A DKIM domain is recorded only when the message carries exactly one
     * {@code DKIM-Signature}, so the passing signature is known to be that one.
     *
     * @param verdicts the status of each verdict by its name ({@code spfVerdict},
     *     {@code dkimVerdict}, {@code dmarcVerdict}); missing ones return null
     * @param envelopeFrom {@code mail.source}
     * @param dkimSignatures every {@code DKIM-Signature} header value
     */
    public static Result fromSesReceipt(Function<String, String> verdicts, String envelopeFrom,
                                        List<String> dkimSignatures) {
        String spf = lower(verdicts.apply("spfVerdict"));
        String dkim = lower(verdicts.apply("dkimVerdict"));
        String dmarc = lower(verdicts.apply("dmarcVerdict"));
        if (spf == null && dkim == null && dmarc == null) {
            return null;
        }

        List<String> dkimDomains = new ArrayList<>();
        if ("pass".equals(dkim) && dkimSignatures != null && dkimSignatures.size() == 1
                && dkimSignatures.get(0) != null) {
            Matcher m = DKIM_SIGNATURE_DOMAIN.matcher(dkimSignatures.get(0));
            if (m.find()) {
                dkimDomains.add(stripTrailingDots(m.group(1).toLowerCase(Locale.ROOT)));
            }
        }

        return new Result(SOURCE_SES, null, spf, domainOf(envelopeFrom), dkim, dkimDomains, dmarc, null);
    }

    /**
     * Find the first {@code Authentication-Results} header in an ordered list of
     * {@code [name, value]} pairs (top of the message first) and parse it.
     */
    public static Result fromOrderedHeaders(Collection<Map.Entry<String, String>> orderedHeaders) {
        if (orderedHeaders == null) {
            return null;
        }
        for (Map.Entry<String, String> header : orderedHeaders) {
            if (header.getKey() != null && "authentication-results".equalsIgnoreCase(header.getKey().trim())) {
                return fromAuthenticationResults(header.getValue());
            }
        }
        return null;
    }

    /**
     * Judge the sender of a message.
     *
     * <p>SES receipt verdicts come from Amazon in a signed notification and are always used. An
     * {@code Authentication-Results} header is only trusted when {@code trustedAuthservIds} is set
     * and names the header's authserv-id: a provider that adds no header of its own would
     * otherwise pass on a header the sender wrote. With the list empty, header results (and
     * missing results) give {@link Verdict#NOT_CONFIGURED}.
     *
     * <p>Passing means DMARC passed (for the From domain, when the result names one), or SPF and
     * DKIM both passed with domains aligned to the From domain (equal, or a subdomain of it).
     *
     * @param trustedAuthservIds lower-cased
     */
    public static Verdict evaluate(Result authentication, String fromDomain, Collection<String> trustedAuthservIds) {
        boolean ses = authentication != null && SOURCE_SES.equals(authentication.source());
        if (ses && authentication.spf() == null && authentication.dkim() == null && authentication.dmarc() == null) {
            return Verdict.NOT_CONFIGURED;
        }
        if (!ses) {
            if (trustedAuthservIds == null || trustedAuthservIds.isEmpty()) {
                return Verdict.NOT_CONFIGURED;
            }
            if (authentication == null || authentication.authservId() == null
                    || !trustedAuthservIds.contains(authentication.authservId().toLowerCase(Locale.ROOT))) {
                return Verdict.FAIL;
            }
        }
        return resultsPass(authentication, fromDomain) ? Verdict.PASS : Verdict.FAIL;
    }

    /** Shorthand for {@code evaluate(...) == PASS}. */
    public static boolean passes(Result authentication, String fromDomain, Collection<String> trustedAuthservIds) {
        return evaluate(authentication, fromDomain, trustedAuthservIds) == Verdict.PASS;
    }

    private static boolean resultsPass(Result authentication, String fromDomain) {
        String from = fromDomain == null ? "" : fromDomain.trim().toLowerCase(Locale.ROOT);
        if (from.isEmpty()) {
            return false;
        }
        if ("pass".equals(authentication.dmarc())) {
            return authentication.dmarcDomain() == null || aligned(authentication.dmarcDomain(), from);
        }
        if (!"pass".equals(authentication.spf()) || !"pass".equals(authentication.dkim())) {
            return false;
        }
        if (authentication.spfDomain() == null || !aligned(authentication.spfDomain(), from)) {
            return false;
        }
        for (String dkimDomain : authentication.dkimDomains()) {
            if (aligned(dkimDomain, from)) {
                return true;
            }
        }
        return false;
    }

    /** The authenticated domain is the From domain or a subdomain of it. */
    public static boolean aligned(String authenticatedDomain, String fromDomain) {
        String authenticated = stripTrailingDots(authenticatedDomain == null ? "" : authenticatedDomain.trim())
                .toLowerCase(Locale.ROOT);
        String from = stripTrailingDots(fromDomain == null ? "" : fromDomain.trim()).toLowerCase(Locale.ROOT);
        return !authenticated.isEmpty() && !from.isEmpty()
                && (authenticated.equals(from) || authenticated.endsWith("." + from));
    }

    /** The domain part of an address, {@code @domain}, or a bare domain; null when there is none. */
    public static String domainOf(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = trimChars(value, " \t\"<>");
        if (trimmed.isEmpty()) {
            return null;
        }
        int at = trimmed.lastIndexOf('@');
        String domain = stripTrailingDots(at >= 0 ? trimmed.substring(at + 1) : trimmed).toLowerCase(Locale.ROOT);
        return domain.isEmpty() ? null : domain;
    }

    /** property => value, such as header.d => example.com. The first of a repeated property wins. */
    private static Map<String, String> properties(String text) {
        Map<String, String> properties = new LinkedHashMap<>();
        Matcher m = PROPERTY.matcher(text);
        while (m.find()) {
            String value = m.group(2);
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            properties.putIfAbsent(m.group(1).toLowerCase(Locale.ROOT), value);
        }
        return properties;
    }

    /** Remove RFC 5322 comments, such as "(sender IP is 192.0.2.1)". */
    static String stripComments(String value) {
        StringBuilder out = new StringBuilder(value.length());
        int depth = 0;
        boolean quoted = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                if (depth == 0) {
                    out.append(c).append(value.charAt(i + 1));
                }
                i++;
                continue;
            }
            if (c == '"' && depth == 0) {
                quoted = !quoted;
            } else if (!quoted && c == '(') {
                depth++;
                continue;
            } else if (!quoted && c == ')' && depth > 0) {
                depth--;
                continue;
            }
            if (depth == 0) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static String stripTrailingDots(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '.') {
            end--;
        }
        return value.substring(0, end);
    }

    private static String trimChars(String value, String chars) {
        int start = 0;
        int end = value.length();
        while (start < end && chars.indexOf(value.charAt(start)) >= 0) {
            start++;
        }
        while (end > start && chars.indexOf(value.charAt(end - 1)) >= 0) {
            end--;
        }
        return value.substring(start, end);
    }
}
