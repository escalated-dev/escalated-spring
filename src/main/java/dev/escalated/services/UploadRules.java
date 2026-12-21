package dev.escalated.services;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The rules a stored attachment follows, as a live upload does: an allowed extension, the type
 * taken from that extension (never from the sender's claim) and no content a browser would read
 * as markup. Used by imports and by inbound mail.
 */
public final class UploadRules {

    /**
     * The extensions Laravel's live uploads accept ({@code mimes:} on CreateTicketRequest and
     * ReplyToTicketRequest), with the type each is stored as.
     */
    public static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"), Map.entry("png", "image/png"),
            Map.entry("gif", "image/gif"), Map.entry("webp", "image/webp"), Map.entry("pdf", "application/pdf"),
            Map.entry("doc", "application/msword"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            Map.entry("xls", "application/vnd.ms-excel"),
            Map.entry("xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
            Map.entry("csv", "text/csv"), Map.entry("txt", "text/plain"), Map.entry("zip", "application/zip"),
            Map.entry("mp4", "video/mp4"), Map.entry("mp3", "audio/mpeg"));

    /** Content a browser would read as markup, refused whatever the file is called. */
    private static final List<String> MARKUP = List.of(
            "<!doctype html", "<html", "<head", "<body", "<script", "<iframe", "<svg", "<?xml");

    private UploadRules() {
    }

    /** The base name of a filename, without control characters ({@code attachment} if none is left). */
    public static String filename(String name) {
        if (name == null) {
            return "attachment";
        }
        String base = name.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").trim();
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            return "attachment";
        }
        return base.length() > 255 ? base.substring(base.length() - 255) : base;
    }

    /** The lower-cased extension of a filename, or an empty string. */
    public static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Whether the content starts as markup (after an optional byte-order mark and whitespace). */
    public static boolean isMarkup(byte[] bytes) {
        String head = new String(bytes, 0, Math.min(bytes.length, 512), StandardCharsets.ISO_8859_1)
                .replace("ï»¿", "").stripLeading().toLowerCase(Locale.ROOT);
        return MARKUP.stream().anyMatch(head::startsWith);
    }
}
