package dev.escalated.services;

import static org.assertj.core.api.Assertions.assertThat;

import dev.escalated.models.Reply;
import dev.escalated.models.Ticket;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

/** The two mail templates a host can send itself show what a requester wrote as text. */
class EmailTemplateEscapingTest {

    @Test
    void theBodyIsText() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/email/");
        resolver.setSuffix(".html");
        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        Ticket ticket = new Ticket();
        ticket.setTicketNumber("ESC-000001");
        ticket.setSubject("Subject");
        ticket.setBody("<b>ticket</b>");
        Reply reply = new Reply();
        reply.setAuthorName("Casey");
        reply.setBody("<b>reply</b>");
        Context context = new Context(Locale.ENGLISH, Map.of("ticket", ticket, "reply", reply));
        assertThat(engine.process("ticket-created", context)).contains("&lt;b&gt;ticket").doesNotContain("<b>ticket");
        assertThat(engine.process("ticket-reply", context)).contains("&lt;b&gt;reply").doesNotContain("<b>reply");
    }
}
