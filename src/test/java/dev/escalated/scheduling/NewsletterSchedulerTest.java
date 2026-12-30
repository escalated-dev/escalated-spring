package dev.escalated.scheduling;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.models.newsletter.Newsletter;
import dev.escalated.repositories.NewsletterRepository;
import dev.escalated.services.newsletter.NewsletterDispatcher;
import dev.escalated.services.newsletter.NewsletterPlanner;
import java.util.List;
import org.junit.jupiter.api.Test;

class NewsletterSchedulerTest {

    @Test
    void aNewsletterThatCannotBePlannedDoesNotHoldUpTheOthers() {
        EscalatedProperties properties = new EscalatedProperties();
        properties.getNewsletters().setEnabled(true);
        Newsletter broken = mock(Newsletter.class);
        when(broken.getId()).thenReturn(1L);
        Newsletter fine = mock(Newsletter.class);
        when(fine.getId()).thenReturn(2L);
        NewsletterRepository newsletters = mock(NewsletterRepository.class);
        when(newsletters.findByStatusAndScheduledAtLessThanEqual(eq("scheduled"), any()))
                .thenReturn(List.of(broken, fine));
        NewsletterPlanner planner = mock(NewsletterPlanner.class);
        doThrow(new IllegalStateException("broken list")).when(planner).planScheduled(1L);
        NewsletterDispatcher dispatcher = mock(NewsletterDispatcher.class);

        new NewsletterScheduler(properties, newsletters, planner, dispatcher).dispatchNewsletters();

        verify(planner).planScheduled(2L);
        verify(dispatcher).dispatchBatch();
    }
}
