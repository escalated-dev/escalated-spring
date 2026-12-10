package dev.escalated.services.email;

import dev.escalated.services.email.TicketMail.Content;
import dev.escalated.services.email.TicketMail.Fact;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Subjects and bodies of the ticket notification emails. The subjects are escalated-laravel's
 * ({@code [ESC-000042] New Ticket: ...}), so a mailbox threads a ticket the same whichever
 * backend sent it.
 *
 * <p>Ticket descriptions and reply bodies may hold HTML from the editor. They are reduced to
 * plain text here, and the HTML template escapes that text, so no markup from a ticket reaches
 * an email as markup.
 */
public final class TicketMailContent {

    public static final String VIEW_TICKET = "View ticket";

    private static final Pattern BREAK = Pattern.compile("(?i)<br\\s*/?>");
    private static final Pattern BLOCK_END = Pattern.compile("(?i)</(p|div|li|h[1-6]|blockquote|pre|tr)\\s*>");
    private static final Pattern LIST_ITEM = Pattern.compile("(?i)<li[^>]*>");
    private static final Pattern TAG = Pattern.compile("<[^>]*>");
    private static final Pattern TRAILING_SPACE = Pattern.compile("[ \\t]+\\n");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n{3,}");

    /** Who reads the email: changes the wording, not the facts. */
    public enum Audience {
        REQUESTER, AGENT
    }

    private TicketMailContent() {
    }

    /** A ticket body as plain text: line breaks kept, tags dropped, common entities decoded. */
    public static String plainText(String body) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        String text = body.replace("\r\n", "\n").replace('\r', '\n');
        text = BREAK.matcher(text).replaceAll("\n");
        text = BLOCK_END.matcher(text).replaceAll("\n");
        text = LIST_ITEM.matcher(text).replaceAll("- ");
        text = TAG.matcher(text).replaceAll("");
        text = text.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#039;", "'")
                .replace("&amp;", "&");
        text = TRAILING_SPACE.matcher(text).replaceAll("\n");
        text = BLANK_LINES.matcher(text).replaceAll("\n\n");
        return text.trim();
    }

    /** A status as people read it: {@code WAITING_ON_CUSTOMER} is "Waiting on customer". */
    public static String statusLabel(String status) {
        if (status == null || status.isBlank()) {
            return "";
        }
        String words = status.trim().replace('_', ' ').replace('-', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(words.charAt(0)) + words.substring(1);
    }

    private static List<Fact> ticketFacts(String reference, String subject, String priority) {
        return List.of(
                new Fact("Reference", reference),
                new Fact("Subject", subject),
                new Fact("Priority", statusLabel(priority)));
    }

    public static String newTicketSubject(String reference, String subject) {
        return "[" + reference + "] New Ticket: " + subject;
    }

    /** A new ticket: a receipt for the requester, a heads-up for its assignee. */
    public static Content newTicket(String reference, String subject, String priority, String description,
                                    Audience audience, String url) {
        return new Content(
                "New support ticket",
                audience == Audience.AGENT
                        ? "A new support ticket has been created."
                        : "We have received your support request.",
                ticketFacts(reference, subject, priority),
                plainText(description),
                url,
                VIEW_TICKET);
    }

    public static String replySubject(String reference, String subject) {
        return "Re: [" + reference + "] " + subject;
    }

    /**
     * A public reply. The requester's email carries the agent's words; an agent's email carries
     * the customer's (or a colleague's) words, worded by {@code fromCustomer}.
     */
    public static Content reply(String reference, String subject, String replyBody, Audience audience,
                                boolean fromCustomer, String url) {
        String intro;
        if (audience == Audience.REQUESTER) {
            intro = "A new reply has been added to your support ticket.";
        } else if (fromCustomer) {
            intro = "The customer has replied to ticket " + reference + ".";
        } else {
            intro = "A new reply has been added to ticket " + reference + ".";
        }
        return new Content(
                "New reply on " + reference,
                intro,
                List.of(new Fact("Subject", subject)),
                plainText(replyBody),
                url,
                VIEW_TICKET);
    }

    public static String assignedSubject(String reference) {
        return "[" + reference + "] Ticket Assigned to You";
    }

    /** The ticket was assigned to the recipient. Carries the customer's request. */
    public static Content assigned(String reference, String subject, String priority, String description,
                                   String url) {
        return new Content(
                "Ticket assigned to you",
                "A support ticket has been assigned to you.",
                ticketFacts(reference, subject, priority),
                plainText(description),
                url,
                VIEW_TICKET);
    }

    public static String statusSubject(String reference, String newStatus) {
        return "[" + reference + "] Status Updated: " + statusLabel(newStatus);
    }

    /** The ticket's status changed. */
    public static Content statusChanged(String reference, String subject, String oldStatus, String newStatus,
                                        Audience audience, String url) {
        return new Content(
                "Ticket status updated",
                audience == Audience.REQUESTER
                        ? "The status of your support ticket has been updated."
                        : "The status of ticket " + reference + " has been updated.",
                List.of(
                        new Fact("Reference", reference),
                        new Fact("Subject", subject),
                        new Fact("Previous status", statusLabel(oldStatus)),
                        new Fact("New status", statusLabel(newStatus))),
                "",
                url,
                VIEW_TICKET);
    }
}
