package dev.escalated.services.email;

/**
 * One person a ticket email goes to. Every message has exactly one recipient, and the
 * Reply-To is built for that recipient ({@code EmailService.replyToFor}): while agent replies by
 * email are on, a staff member who is not the ticket's requester gets an address bound to them.
 *
 * @param email the address the message is sent to
 * @param name the display name, or null
 * @param agentId the recipient's {@code AgentProfile} id, or null when the recipient is not
 *     staff (a requester)
 * @param agent whether the recipient is an agent or admin
 * @param requester whether the recipient is the ticket's requester (a staff member can be both)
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

    /**
     * This recipient, marked as the ticket's requester when {@code requesterEmail} is their
     * address. A staff member who requested the ticket keeps the ticket's Reply-To.
     */
    public MailRecipient requesterIf(String requesterEmail) {
        boolean same = email != null && requesterEmail != null && !requesterEmail.isBlank()
                && email.trim().equalsIgnoreCase(requesterEmail.trim());
        return same && !requester ? new MailRecipient(email, name, agentId, agent, true) : this;
    }
}
