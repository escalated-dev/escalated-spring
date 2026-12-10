package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.services.email.TicketMail.Content;
import dev.escalated.services.email.TicketMailContent.Audience;
import org.junit.jupiter.api.Test;

class TicketMailContentTest {

    @Test
    void subjectsMatchEscalatedLaravel() {
        assertThat(TicketMailContent.newTicketSubject("ESC-000042", "Printer on fire"))
                .isEqualTo("[ESC-000042] New Ticket: Printer on fire");
        assertThat(TicketMailContent.replySubject("ESC-000042", "Printer on fire"))
                .isEqualTo("Re: [ESC-000042] Printer on fire");
        assertThat(TicketMailContent.assignedSubject("ESC-000042")).isEqualTo("[ESC-000042] Ticket Assigned to You");
        assertThat(TicketMailContent.statusSubject("ESC-000042", "WAITING_ON_CUSTOMER"))
                .isEqualTo("[ESC-000042] Status Updated: Waiting on customer");
    }

    @Test
    void plainTextDropsMarkupAndKeepsLineBreaks() {
        String text = TicketMailContent.plainText(
                "<p>Hello <strong>there</strong></p><p>Line one<br>Line two</p><ul><li>a</li><li>b</li></ul>"
                        + "<script>alert(1)</script>&lt;b&gt; &amp; &quot;q&quot;");

        assertThat(text).doesNotContain("<p>", "<strong>", "<script>", "<li>");
        assertThat(text).contains("Hello there\n", "Line one\nLine two", "- a", "- b", "<b> & \"q\"");
        assertThat(TicketMailContent.plainText(null)).isEmpty();
        assertThat(TicketMailContent.plainText("a\r\n\r\n\r\n\r\nb")).isEqualTo("a\n\nb");
    }

    @Test
    void requesterAndAgentWordingDiffers() {
        Content requester = TicketMailContent.reply("ESC-1", "Help", "Hi", Audience.REQUESTER, false, null);
        Content customerReply = TicketMailContent.reply("ESC-1", "Help", "Hi", Audience.AGENT, true, null);
        Content colleagueReply = TicketMailContent.reply("ESC-1", "Help", "Hi", Audience.AGENT, false, null);

        assertThat(requester.intro()).isEqualTo("A new reply has been added to your support ticket.");
        assertThat(customerReply.intro()).isEqualTo("The customer has replied to ticket ESC-1.");
        assertThat(colleagueReply.intro()).isEqualTo("A new reply has been added to ticket ESC-1.");
        assertThat(TicketMailContent.newTicket("ESC-1", "Help", "HIGH", "", Audience.AGENT, null).intro())
                .isEqualTo("A new support ticket has been created.");
        assertThat(TicketMailContent.newTicket("ESC-1", "Help", "HIGH", "", Audience.REQUESTER, null).intro())
                .isEqualTo("We have received your support request.");
    }

    @Test
    void plainTextPartCarriesFactsMessageAndLink() {
        Content content = TicketMailContent.newTicket("ESC-1", "Help", "HIGH", "<p>My printer</p>",
                Audience.AGENT, "https://support.example.com/escalated/agent/tickets/ESC-1");

        assertThat(content.text())
                .contains("A new support ticket has been created.")
                .contains("Reference: ESC-1", "Subject: Help", "Priority: High")
                .contains("My printer")
                .contains("View ticket: https://support.example.com/escalated/agent/tickets/ESC-1");
    }

    @Test
    void emptyFactsAndMissingLinksAreLeftOut() {
        Content content = TicketMailContent.newTicket("ESC-1", "Help", null, "", Audience.REQUESTER, null);

        assertThat(content.facts()).extracting(TicketMail.Fact::label).containsExactly("Reference", "Subject");
        assertThat(content.text()).doesNotContain("Priority", "View ticket");
        assertThat(content.paragraphs()).isEmpty();
    }

    @Test
    void statusChangeNamesBothStatuses() {
        Content content = TicketMailContent.statusChanged("ESC-1", "Help", "OPEN", "RESOLVED", Audience.REQUESTER, null);

        assertThat(content.text()).contains("Previous status: Open", "New status: Resolved");
        assertThat(TicketMailContent.statusLabel("waiting-on-parts")).isEqualTo("Waiting on parts");
    }
}
