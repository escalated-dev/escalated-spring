package dev.escalated.services.email;

/**
 * One person a ticket email goes to. Every message has exactly one recipient, and the
 * Reply-To is built for that recipient ({@code EmailService.replyToFor}), so an agent's
 * address can later be bound to the agent it was sent to without changing the callers.
 *
 * @param email the address the message is sent to
 * @param name the display name, or null
 * @param agentId the recipient's {@code AgentProfile} id, or null when the recipient is not
 *     staff (a requester)
 * @param agent whether the recipient is an agent or admin
 * @param requester whether the recipient is the ticket's requester
 */
public record MailRecipient(String email, String name, Long agentId, boolean agent, boolean requester) {

    /** The ticket's requester: never staff, whatever their address. */
    public static MailRecipient requester(String email, String name) {
        return new MailRecipient(email, name, null, false, true);
    }

    /** An agent or admin, by their profile. */
    public static MailRecipient staff(String email, String name, Long agentId) {
        return new MailRecipient(email, name, agentId, true, false);
    }
}
