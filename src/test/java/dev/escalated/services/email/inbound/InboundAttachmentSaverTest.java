package dev.escalated.services.email.inbound;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.Attachment;
import dev.escalated.models.Ticket;
import dev.escalated.repositories.AttachmentRepository;
import dev.escalated.repositories.ReplyRepository;
import dev.escalated.repositories.TicketRepository;
import dev.escalated.services.email.inbound.InboundEmailService.Outcome;
import dev.escalated.services.email.inbound.InboundEmailService.ProcessResult;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

class InboundAttachmentSaverTest {

    private AttachmentStorage storage;
    private ObjectProvider<AttachmentStorage> provider;
    private AttachmentRepository attachments;
    private TicketRepository tickets;
    private ReplyRepository replies;
    private EscalatedProperties properties;
    private Ticket ticket;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        storage = mock(AttachmentStorage.class);
        when(storage.put(anyString(), any(), anyString())).thenReturn("stored/path");
        provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(storage);
        attachments = mock(AttachmentRepository.class);
        tickets = mock(TicketRepository.class);
        replies = mock(ReplyRepository.class);
        properties = new EscalatedProperties();
        EscalatedProperties.ImportsProperties imports = new EscalatedProperties.ImportsProperties();
        imports.setAttachmentMaxKb(1);
        properties.setImports(imports);
        ticket = new Ticket();
        when(tickets.findById(42L)).thenReturn(Optional.of(ticket));
    }

    private static InboundMessage message(List<InboundAttachment> files) {
        return new InboundMessage("alice@example.com", null, "support@example.com", "Hi", "body", null,
                null, null, null, Map.of(), files);
    }

    @Test
    void savesAllowedFilesOnTheNewTicketUnderTheUploadRules() {
        InboundMessage message = message(List.of(
                new InboundAttachment("report.pdf", "application/pdf", 13L, "%PDF-1.4 data".getBytes(), null),
                new InboundAttachment("run.exe", "application/x-msdownload", 2L, "MZ".getBytes(), null),
                new InboundAttachment("big.pdf", "application/pdf", 2048L, new byte[2048], null),
                new InboundAttachment("page.txt", "text/plain", 15L, "<html>hi</html>".getBytes(), null),
                new InboundAttachment("remote.pdf", "application/pdf", 10L, null, "https://example.com/f")));

        int saved = new InboundAttachmentSaver(provider, attachments, tickets, replies, properties)
                .save(message, new ProcessResult(Outcome.CREATED_NEW, 42L, null, List.of()));

        assertThat(saved).isEqualTo(1);
        verify(storage).put(eq("report.pdf"), eq("%PDF-1.4 data".getBytes()), eq("application/pdf"));
        ArgumentCaptor<Attachment> row = ArgumentCaptor.forClass(Attachment.class);
        verify(attachments, times(1)).save(row.capture());
        assertThat(row.getValue().getTicket()).isSameAs(ticket);
        assertThat(row.getValue().getFileName()).isEqualTo("report.pdf");
        assertThat(row.getValue().getFilePath()).isEqualTo("stored/path");
        assertThat(row.getValue().getFileSize()).isEqualTo(13L);
    }

    @Test
    void withoutAStorageBeanNothingIsSaved() {
        when(provider.getIfAvailable()).thenReturn(null);
        InboundMessage message = message(List.of(
                new InboundAttachment("report.pdf", "application/pdf", 13L, "%PDF-1.4 data".getBytes(), null)));

        int saved = new InboundAttachmentSaver(provider, attachments, tickets, replies, properties)
                .save(message, new ProcessResult(Outcome.CREATED_NEW, 42L, null, List.of()));

        assertThat(saved).isZero();
        verify(attachments, never()).save(any());
    }

    @Test
    void skippedOrRejectedMailSavesNothing() {
        InboundMessage message = message(List.of(
                new InboundAttachment("report.pdf", "application/pdf", 13L, "%PDF-1.4 data".getBytes(), null)));

        int saved = new InboundAttachmentSaver(provider, attachments, tickets, replies, properties)
                .save(message, new ProcessResult(Outcome.SKIPPED, null, null, List.of()));

        assertThat(saved).isZero();
        verify(storage, never()).put(anyString(), any(), anyString());
    }
}
