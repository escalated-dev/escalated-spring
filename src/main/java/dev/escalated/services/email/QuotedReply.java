package dev.escalated.services.email;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cuts the quoted history off an emailed reply, so only the new text is saved on the ticket.
 * Ported from escalated-laravel's {@code Mail/QuotedReply}.
 *
 * <p>The cut is made at the earliest of:
 * <ol>
 *   <li>the marker line every notification carries while agent replies or requester stripping are
 *       on, {@code ##- Reply above this line -##} (any line between {@code ##-} and {@code -##}
 *       counts, so every language works);</li>
 *   <li>a {@code -----Original Message-----} line (Outlook desktop, Lotus);</li>
 *   <li>an {@code On <date>, <name> wrote:} line (Gmail, Apple Mail, Thunderbird), also when a
 *       client wraps it over two or three lines or quotes it with {@code >};</li>
 *   <li>an Outlook header block: a {@code From:} line followed within four lines by {@code Sent:}
 *       or {@code Date:}, together with the {@code ____} rule above it.</li>
 * </ol>
 *
 * <p>Items 2 to 4 are also matched in German, French, Spanish, Dutch and Italian. Text above the
 * cut is kept as written. If nothing is left above the cut (someone replied below the quote), the
 * body is kept whole by default rather than losing what they wrote; agent replies pass
 * {@code keepWholeIfEmpty = false} and are rejected instead.
 *
 * <p>HTML bodies are cut at the first quote container Gmail, Apple Mail or Outlook writes
 * ({@code gmail_quote}, {@code blockquote type=cite}, {@code divRplyFwdMsg} /
 * {@code appendonsend}, the Outlook border-top header div) or the first text matching items 1 to
 * 3. The markup above the cut is kept as written, with the elements still open at the cut closed.
 * A full document is cut inside its {@code <body>}, and only the body's content is returned. A
 * small tokenizer finds the cut, so no HTML parser is needed.
 */
public final class QuotedReply {

    /** The words of the marker line put at the top of notifications. */
    public static final String MARKER_TEXT = "Reply above this line";

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    /** A marker line, possibly quoted with "&gt;" by the replying client. */
    private static final Pattern MARKER = Pattern.compile("^[\\s>\\uFEFF\\u200B]*##-.*-##\\s*$", FLAGS);

    private static final Pattern ORIGINAL_MESSAGE = Pattern.compile(
            "^[\\s>]*-{2,}\\s*(Original Message|Ursprüngliche Nachricht|Message d'origine|Mensaje original"
                    + "|Oorspronkelijk bericht|Messaggio originale)\\s*-{2,}\\s*$", FLAGS);

    private static final String WROTE_WORDS = "(wrote|schrieb|a écrit|escribió|schreef|ha scritto)";

    /** A complete attribution line ending in "wrote:" (or a translation). */
    private static final Pattern WROTE = Pattern.compile("^[\\s>]*(On|Am|Le|El|Op|Il)\\s.+" + WROTE_WORDS + "\\s*:\\s*$", FLAGS);
    private static final Pattern WROTE_START = Pattern.compile("^[\\s>]*(On|Am|Le|El|Op|Il)\\s.+", FLAGS);
    private static final Pattern WROTE_END = Pattern.compile(WROTE_WORDS + "\\s*:\\s*$", FLAGS);

    private static final Pattern HEADER_FROM = Pattern.compile("^[\\s>]*\\*?(From|Von|De|Van|Da)\\s*:\\*?\\s*\\S", FLAGS);
    private static final Pattern HEADER_SENT = Pattern.compile(
            "^[\\s>]*\\*?(Sent|Date|Gesendet|Datum|Envoyé|Enviado|Fecha|Verzonden|Inviato|Data)\\s*:\\*?\\s*\\S", FLAGS);

    private static final Pattern RULE = Pattern.compile("^[\\s>]*_{8,}\\s*$");
    private static final Pattern LINE_BREAK = Pattern.compile("\\r\\n|\\r|\\n");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern ENTITY = Pattern.compile("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{1,31});");

    private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
            Map.entry("amp", "&"), Map.entry("lt", "<"), Map.entry("gt", ">"), Map.entry("quot", "\""),
            Map.entry("apos", "'"), Map.entry("nbsp", " "), Map.entry("ndash", "–"),
            Map.entry("mdash", "—"), Map.entry("hellip", "…"), Map.entry("lsquo", "‘"),
            Map.entry("rsquo", "’"), Map.entry("ldquo", "“"), Map.entry("rdquo", "”"),
            Map.entry("copy", "©"), Map.entry("reg", "®"), Map.entry("zwnj", "‌"),
            Map.entry("zwj", "‍"));

    private QuotedReply() {
    }

    /** The marker line put at the top of notifications. */
    public static String markerLine() {
        return "##- " + MARKER_TEXT + " -##";
    }

    /** Cut quoted history from a plain-text body, keeping it whole if nothing is left. */
    public static String stripText(String text) {
        return stripText(text, true);
    }

    /** Cut quoted history from a plain-text body. */
    public static String stripText(String text, boolean keepWholeIfEmpty) {
        if (text == null) {
            return null;
        }
        String[] lines = LINE_BREAK.split(text, -1);
        Integer cut = cutLine(lines);
        if (cut == null) {
            return text;
        }
        String kept = stripTrailing(String.join("\n", Arrays.copyOfRange(lines, 0, cut)));
        if (kept.isBlank()) {
            return keepWholeIfEmpty ? text : "";
        }
        return kept;
    }

    /** Cut quoted history from an HTML body, keeping it whole if nothing is left. */
    public static String stripHtml(String html) {
        return stripHtml(html, true);
    }

    /** Cut quoted history from an HTML body. */
    public static String stripHtml(String html, boolean keepWholeIfEmpty) {
        if (html == null || html.isBlank()) {
            return html;
        }
        List<Token> tokens = Tokenizer.tokenize(html);

        // A full document (Outlook, Apple Mail): work inside its <body>.
        int regionStart = 0;
        int regionEnd = html.length();
        int first = 0;
        int bodyIndex = indexOf(tokens, 0, Kind.START_TAG, "body");
        if (bodyIndex >= 0) {
            regionStart = tokens.get(bodyIndex).end();
            first = bodyIndex + 1;
            int bodyEnd = indexOf(tokens, first, Kind.END_TAG, "body");
            if (bodyEnd >= 0) {
                regionEnd = tokens.get(bodyEnd).start();
            }
        }

        List<String> open = new ArrayList<>();
        Integer cut = null;
        for (int i = first; i < tokens.size() && tokens.get(i).start() < regionEnd; i++) {
            Token token = tokens.get(i);
            if (token.kind() == Kind.START_TAG) {
                if (isQuoteContainer(token)) {
                    cut = token.start();
                    break;
                }
                if (!token.selfClosing() && !Tokenizer.isVoid(token.name())) {
                    open.add(token.name());
                }
            } else if (token.kind() == Kind.END_TAG) {
                int at = open.lastIndexOf(token.name());
                if (at >= 0) {
                    open.subList(at, open.size()).clear();
                }
            } else if (token.kind() == Kind.TEXT && !token.rawText()
                    && textStartsQuote(decodeEntities(html.substring(token.start(), token.end())))) {
                cut = token.start();
                break;
            }
        }

        if (cut == null) {
            return html;
        }

        StringBuilder kept = new StringBuilder(html.substring(regionStart, cut));
        for (int i = open.size() - 1; i >= 0; i--) {
            kept.append("</").append(open.get(i)).append('>');
        }
        String result = stripTrailing(kept.toString());
        if (htmlToText(result).isBlank()) {
            return keepWholeIfEmpty ? html : "";
        }
        return result;
    }

    /** The text of an HTML fragment: tags removed and entities decoded. */
    public static String htmlToText(String html) {
        if (html == null) {
            return "";
        }
        return decodeEntities(TAG.matcher(html).replaceAll(""));
    }

    /** Decodes numeric character references and the common named entities. */
    static String decodeEntities(String text) {
        if (text == null || text.indexOf('&') < 0) {
            return text;
        }
        Matcher m = ENTITY.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (m.find()) {
            String entity = m.group(1);
            String replacement;
            if (entity.startsWith("#")) {
                try {
                    int codePoint = entity.length() > 1 && (entity.charAt(1) == 'x' || entity.charAt(1) == 'X')
                            ? Integer.parseInt(entity.substring(2), 16)
                            : Integer.parseInt(entity.substring(1));
                    replacement = Character.isValidCodePoint(codePoint) ? new String(Character.toChars(codePoint)) : m.group();
                } catch (NumberFormatException e) {
                    replacement = m.group();
                }
            } else {
                replacement = NAMED_ENTITIES.getOrDefault(entity.toLowerCase(Locale.ROOT), m.group());
            }
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Index of the first line of quoted history, or null. */
    private static Integer cutLine(String[] lines) {
        int count = lines.length;
        for (int i = 0; i < count; i++) {
            String line = lines[i];

            if (MARKER.matcher(line).matches() || ORIGINAL_MESSAGE.matcher(line).matches()) {
                return includeRuleAbove(lines, i);
            }

            if (WROTE.matcher(line).matches()) {
                return i;
            }

            // Gmail wraps a long attribution: "On ..., Name <" / "address> wrote:".
            if (WROTE_START.matcher(line).matches()) {
                for (int j = i + 1; j <= Math.min(i + 2, count - 1); j++) {
                    if (lines[j].isBlank()) {
                        break;
                    }
                    if (WROTE_END.matcher(lines[j]).find()) {
                        return i;
                    }
                }
            }

            if (HEADER_FROM.matcher(line).find()) {
                for (int j = i + 1; j <= Math.min(i + 4, count - 1); j++) {
                    if (HEADER_SENT.matcher(lines[j]).find()) {
                        return includeRuleAbove(lines, i);
                    }
                }
            }
        }
        return null;
    }

    /** Move a cut up to an Outlook "________" rule just above it, skipping blank lines between them. */
    private static int includeRuleAbove(String[] lines, int index) {
        for (int k = index - 1; k >= 0; k--) {
            if (lines[k].isBlank()) {
                continue;
            }
            return RULE.matcher(lines[k]).matches() ? k : index;
        }
        return index;
    }

    private static boolean textStartsQuote(String text) {
        for (String line : LINE_BREAK.split(text, -1)) {
            if (MARKER.matcher(line).matches() || ORIGINAL_MESSAGE.matcher(line).matches()
                    || WROTE.matcher(line).matches()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isQuoteContainer(Token element) {
        String tag = element.name();
        Set<String> classes = Set.of(element.attribute("class").toLowerCase(Locale.ROOT).trim().split("\\s+"));
        String id = element.attribute("id").toLowerCase(Locale.ROOT);
        String style = WHITESPACE.matcher(element.attribute("style")).replaceAll("").toLowerCase(Locale.ROOT);

        return classes.contains("gmail_quote")                                                        // Gmail
                || ("blockquote".equals(tag) && "cite".equalsIgnoreCase(element.attribute("type")))   // Apple Mail, Thunderbird
                || classes.contains("moz-cite-prefix")                                                // Thunderbird attribution
                || "divrplyfwdmsg".equals(id) || "appendonsend".equals(id)                            // Outlook on the web
                || classes.contains("outlookmessageheader")
                || ("div".equals(tag) && style.contains("border:none;border-top:solid"));             // Outlook desktop header
    }

    private static int indexOf(List<Token> tokens, int from, Kind kind, String name) {
        for (int i = from; i < tokens.size(); i++) {
            if (tokens.get(i).kind() == kind && tokens.get(i).name().equals(name)) {
                return i;
            }
        }
        return -1;
    }

    private static String stripTrailing(String value) {
        int end = value.length();
        while (end > 0 && Character.isWhitespace(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    private enum Kind {
        TEXT, START_TAG, END_TAG, OTHER
    }

    private record Token(Kind kind, int start, int end, String name, boolean selfClosing, boolean rawText,
                         Map<String, String> attributes) {

        static Token of(Kind kind, int start, int end) {
            return new Token(kind, start, end, "", false, false, Map.of());
        }

        String attribute(String attributeName) {
            return attributes.getOrDefault(attributeName.toLowerCase(Locale.ROOT), "");
        }
    }

    /**
     * A small, forgiving HTML tokenizer: enough to find where the quoted history starts in a mail
     * client's markup. It does not build a tree; {@link #stripHtml} tracks the open elements itself.
     */
    private static final class Tokenizer {

        private static final Set<String> VOID_ELEMENTS = Set.of(
                "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr");
        private static final Set<String> RAW_TEXT_ELEMENTS = Set.of("script", "style", "textarea", "title");

        private Tokenizer() {
        }

        static boolean isVoid(String name) {
            return VOID_ELEMENTS.contains(name);
        }

        static List<Token> tokenize(String html) {
            List<Token> tokens = new ArrayList<>();
            int i = 0;
            int textStart = 0;
            int length = html.length();
            while (i < length) {
                if (html.charAt(i) != '<' || i + 1 >= length) {
                    i++;
                    continue;
                }
                char next = html.charAt(i + 1);
                if (html.startsWith("<!--", i)) {
                    flush(tokens, textStart, i);
                    int close = html.indexOf("-->", i + 4);
                    int end = close < 0 ? length : close + 3;
                    tokens.add(Token.of(Kind.OTHER, i, end));
                    i = end;
                    textStart = end;
                } else if (next == '!' || next == '?') {
                    flush(tokens, textStart, i);
                    int close = html.indexOf('>', i);
                    int end = close < 0 ? length : close + 1;
                    tokens.add(Token.of(Kind.OTHER, i, end));
                    i = end;
                    textStart = end;
                } else if (next == '/' && i + 2 < length && isAsciiLetter(html.charAt(i + 2))) {
                    flush(tokens, textStart, i);
                    int nameStart = i + 2;
                    int nameEnd = nameStart;
                    while (nameEnd < length && !Character.isWhitespace(html.charAt(nameEnd))
                            && html.charAt(nameEnd) != '>' && html.charAt(nameEnd) != '/') {
                        nameEnd++;
                    }
                    int close = html.indexOf('>', nameEnd);
                    int end = close < 0 ? length : close + 1;
                    tokens.add(new Token(Kind.END_TAG, i, end, html.substring(nameStart, nameEnd).toLowerCase(Locale.ROOT),
                            false, false, Map.of()));
                    i = end;
                    textStart = end;
                } else if (isAsciiLetter(next)) {
                    flush(tokens, textStart, i);
                    Token token = readStartTag(html, i);
                    tokens.add(token);
                    i = token.end();
                    textStart = i;
                    if (!token.selfClosing() && RAW_TEXT_ELEMENTS.contains(token.name())) {
                        int close = indexOfIgnoreCase(html, "</" + token.name(), i);
                        int end = close < 0 ? length : close;
                        if (end > i) {
                            tokens.add(new Token(Kind.TEXT, i, end, "", false, true, Map.of()));
                        }
                        i = end;
                        textStart = end;
                    }
                } else {
                    i++;
                }
            }
            flush(tokens, textStart, length);
            return tokens;
        }

        private static void flush(List<Token> tokens, int start, int end) {
            if (end > start) {
                tokens.add(Token.of(Kind.TEXT, start, end));
            }
        }

        private static Token readStartTag(String html, int start) {
            int length = html.length();
            int i = start + 1;
            int nameStart = i;
            while (i < length && !Character.isWhitespace(html.charAt(i)) && html.charAt(i) != '>' && html.charAt(i) != '/') {
                i++;
            }
            String name = html.substring(nameStart, i).toLowerCase(Locale.ROOT);
            Map<String, String> attributes = new LinkedHashMap<>();
            boolean selfClosing = false;

            while (i < length) {
                while (i < length && Character.isWhitespace(html.charAt(i))) {
                    i++;
                }
                if (i >= length) {
                    break;
                }
                char c = html.charAt(i);
                if (c == '>') {
                    return new Token(Kind.START_TAG, start, i + 1, name, selfClosing, false, attributes);
                }
                if (c == '/') {
                    selfClosing = true;
                    i++;
                    continue;
                }
                selfClosing = false;
                int attrStart = i;
                while (i < length && !Character.isWhitespace(html.charAt(i))
                        && html.charAt(i) != '=' && html.charAt(i) != '>' && html.charAt(i) != '/') {
                    i++;
                }
                if (i == attrStart) {
                    i++;
                    continue;
                }
                String attrName = html.substring(attrStart, i).toLowerCase(Locale.ROOT);
                while (i < length && Character.isWhitespace(html.charAt(i))) {
                    i++;
                }
                String value = "";
                if (i < length && html.charAt(i) == '=') {
                    i++;
                    while (i < length && Character.isWhitespace(html.charAt(i))) {
                        i++;
                    }
                    if (i < length && (html.charAt(i) == '"' || html.charAt(i) == '\'')) {
                        char quote = html.charAt(i);
                        int close = html.indexOf(quote, i + 1);
                        int end = close < 0 ? length : close;
                        value = html.substring(i + 1, end);
                        i = Math.min(length, end + 1);
                    } else {
                        int valueStart = i;
                        while (i < length && !Character.isWhitespace(html.charAt(i)) && html.charAt(i) != '>') {
                            i++;
                        }
                        value = html.substring(valueStart, i);
                    }
                }
                attributes.putIfAbsent(attrName, decodeEntities(value));
            }
            return new Token(Kind.START_TAG, start, length, name, selfClosing, false, attributes);
        }

        private static boolean isAsciiLetter(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static int indexOfIgnoreCase(String html, String needle, int from) {
            return html.toLowerCase(Locale.ROOT).indexOf(needle.toLowerCase(Locale.ROOT), from);
        }
    }
}
