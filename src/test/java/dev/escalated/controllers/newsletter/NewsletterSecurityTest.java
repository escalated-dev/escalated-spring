package dev.escalated.controllers.newsletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.escalated.config.EscalatedProperties;
import dev.escalated.config.EscalatedTransactionManagers;
import dev.escalated.models.AgentProfile;
import dev.escalated.models.Contact;
import dev.escalated.models.Role;
import dev.escalated.models.newsletter.Newsletter;
import dev.escalated.models.newsletter.NewsletterDelivery;
import dev.escalated.models.newsletter.NewsletterList;
import dev.escalated.repositories.AgentProfileRepository;
import dev.escalated.repositories.ContactRepository;
import dev.escalated.repositories.NewsletterDeliveryRepository;
import dev.escalated.repositories.NewsletterListRepository;
import dev.escalated.repositories.NewsletterRepository;
import dev.escalated.repositories.NewsletterTemplateRepository;
import dev.escalated.repositories.PermissionRepository;
import dev.escalated.repositories.RoleRepository;
import dev.escalated.services.PermissionSeeder;
import dev.escalated.services.newsletter.NewsletterDispatcher;
import dev.escalated.services.newsletter.NewsletterPlanner;
import dev.escalated.services.newsletter.NewsletterRenderer;
import hostapp.HostApplication;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Which newsletters may still be changed, by whom, and where click links lead. */
@SpringBootTest(classes = HostApplication.class)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"spring.mail.host=localhost", "escalated.newsletters.enabled=true"})
class NewsletterSecurityTest {

    private static final String ADMIN = "/escalated/api/admin/newsletters";

    @Autowired private MockMvc mvc;
    @Autowired private EscalatedProperties properties;
    @Autowired private AgentProfileRepository agents;
    @Autowired private RoleRepository roles;
    @Autowired private PermissionRepository permissions;
    @Autowired private PermissionSeeder seeder;
    @Autowired private NewsletterRepository newsletters;
    @Autowired private NewsletterListRepository lists;
    @Autowired private NewsletterDeliveryRepository deliveries;
    @Autowired private ContactRepository contacts;
    @Autowired private NewsletterTemplateRepository templates;
    @MockitoSpyBean private NewsletterPlanner planner;
    @Autowired private NewsletterRenderer renderer;
    @Autowired @Qualifier(EscalatedTransactionManagers.ESCALATED) private PlatformTransactionManager transactions;

    private NewsletterList list;
    private String unique;

    @BeforeEach
    void seed() {
        seeder.seed();
        unique = UUID.randomUUID().toString().substring(0, 8);
        list = new NewsletterList();
        list.setName("Empty " + unique);
        list.setKind("static");
        list = lists.save(list);
        properties.getAccess().setRolesPermissions(true);
    }

    @AfterEach
    void switchOff() {
        properties.getAccess().setRolesPermissions(null);
    }

    private AgentProfile admin(String... slugs) {
        Role role = new Role();
        role.setName("news-" + UUID.randomUUID().toString().substring(0, 8));
        role.setPermissions(new HashSet<>());
        for (String slug : slugs) {
            role.getPermissions().add(permissions.findByName(slug).orElseThrow());
        }
        AgentProfile admin = new AgentProfile();
        admin.setName("Admin");
        admin.setEmail("news-" + UUID.randomUUID() + "@example.com");
        admin.setAgent(true);
        admin.setAdmin(true);
        admin.setRole(roles.save(role));
        return agents.save(admin);
    }

    private Newsletter newsletter(String status, String body) {
        Newsletter newsletter = new Newsletter();
        newsletter.setSubject("Original " + unique);
        newsletter.setFromEmail("news@example.com");
        newsletter.setTargetListId(list.getId());
        newsletter.setTheme("default");
        newsletter.setBodyMarkdown(body);
        newsletter.setStatus(status);
        newsletter.setScheduledAt("scheduled".equals(status) ? Instant.now().plusSeconds(3600) : null);
        return newsletters.save(newsletter);
    }

    private ResultActions update(AgentProfile who, Newsletter newsletter, String status) throws Exception {
        return mvc.perform(put(ADMIN + "/" + newsletter.getId()).with(user(who.getEmail()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"subject\":\"Changed\",\"from_email\":\"news@example.com\",\"target_list_id\":" + list.getId()
                        + ",\"status\":\"" + status + "\"}"));
    }

    private String subject(Newsletter newsletter) {
        return newsletters.findById(newsletter.getId()).orElseThrow().getSubject();
    }

    @Test
    void aNewsletterThatIsSendingOrSentCannotBeChanged() throws Exception {
        AgentProfile sender = admin("newsletters.manage", "newsletters.send");
        for (String status : new String[] {"sending", "sent", "paused", "failed"}) {
            Newsletter newsletter = newsletter(status, "Hi");
            update(sender, newsletter, "draft").andExpect(status().isUnprocessableContent());
            update(sender, newsletter, "sending").andExpect(status().isUnprocessableContent());
            assertThat(subject(newsletter)).startsWith("Original");
            newsletters.delete(newsletter);
        }
    }

    @Test
    void changingAScheduledNewsletterNeedsTheSendPermission() throws Exception {
        AgentProfile manager = admin("newsletters.manage");
        Newsletter scheduled = newsletter("scheduled", "Hi");
        update(manager, scheduled, "draft").andExpect(status().isForbidden());
        assertThat(subject(scheduled)).startsWith("Original");
        update(admin("newsletters.manage", "newsletters.send"), scheduled, "draft").andExpect(status().isOk());
        assertThat(subject(scheduled)).isEqualTo("Changed");

        Newsletter draft = newsletter("draft", "Hi");
        update(manager, draft, "draft").andExpect(status().isOk());
        assertThat(subject(draft)).isEqualTo("Changed");
    }

    @Test
    void aNewNewsletterIsNotSeenSendingBeforeItIsPlanned() throws Exception {
        TransactionTemplate elsewhere = new TransactionTemplate(transactions);
        elsewhere.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        List<Boolean> seen = new ArrayList<>();
        doAnswer(call -> {
            Long id = call.<Newsletter>getArgument(0).getId();
            seen.add(elsewhere.execute(status -> newsletters.existsById(id)));
            return call.callRealMethod();
        }).when(planner).plan(any());

        mvc.perform(post(ADMIN).with(user(admin("newsletters.manage", "newsletters.send").getEmail()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"subject\":\"New\",\"from_email\":\"news@example.com\",\"target_list_id\":"
                                + list.getId() + ",\"status\":\"sending\"}"))
                .andExpect(status().is2xxSuccessful());
        assertThat(seen).containsExactly(false);
    }

    @Test
    void aDraftThatStartsSendingMeanwhileIsNotDeleted() throws Exception {
        String manager = admin("newsletters.manage").getEmail();
        Newsletter draft = newsletter("draft", "Hi");
        ExecutorService other = Executors.newSingleThreadExecutor();
        try {
            Future<Integer> answer = new TransactionTemplate(transactions).execute(status -> {
                Newsletter locked = newsletters.lockById(draft.getId()).orElseThrow();
                locked.setStatus("sending");
                newsletters.saveAndFlush(locked);
                Future<Integer> deletion = other.submit(() -> mvc.perform(
                                delete(ADMIN + "/" + draft.getId()).with(user(manager)))
                        .andReturn().getResponse().getStatus());
                // Long enough for the request to have read the newsletter.
                assertThatThrownBy(() -> deletion.get(500, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                return deletion;
            });
            assertThat(answer.get(10, TimeUnit.SECONDS)).isEqualTo(422);
        } finally {
            other.shutdownNow();
        }
        assertThat(newsletters.existsById(draft.getId())).isTrue();
    }

    @Test
    void theSchedulerSkipsANewsletterChangedMeanwhile() {
        Newsletter draft = newsletter("draft", "Hi");
        draft.setScheduledAt(Instant.now().minusSeconds(60));
        draft = newsletters.save(draft);
        planner.planScheduled(draft.getId());
        Newsletter later = newsletter("scheduled", "Hi");
        planner.planScheduled(later.getId());
        assertThat(newsletters.findById(draft.getId()).orElseThrow().getStatus()).isEqualTo("draft");
        assertThat(newsletters.findById(later.getId()).orElseThrow().getStatus()).isEqualTo("scheduled");
        later.setScheduledAt(Instant.now().minusSeconds(60));
        newsletters.save(later);
        planner.planScheduled(later.getId());
        assertThat(newsletters.findById(later.getId()).orElseThrow().getStatus()).isEqualTo("sending");
    }

    @Test
    void onlyDeliveriesOfANewsletterThatIsSendingAreTakenAndEachOnce() {
        // Rolled back, so the scheduler never sees them.
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            status.setRollbackOnly();
            Long sending = pendingDelivery("sending");
            Long paused = pendingDelivery("paused");
            assertThat(deliveries.findPendingForDispatch(Instant.now(), PageRequest.of(0, 1000)))
                    .extracting(NewsletterDelivery::getId).contains(sending).doesNotContain(paused);
            // Paused, or put off by a failed attempt, since this run read it.
            assertThat(deliveries.claimPending(paused, Instant.now())).isZero();
            Long later = pendingDelivery("sending");
            NewsletterDelivery failed = deliveries.findById(later).orElseThrow();
            failed.setNextAttemptAt(Instant.now().plusSeconds(60));
            deliveries.saveAndFlush(failed);
            assertThat(deliveries.claimPending(later, Instant.now())).isZero();
            assertThat(deliveries.claimPending(sending, Instant.now())).isEqualTo(1);
            assertThat(deliveries.claimPending(sending, Instant.now())).isZero();
        });
    }

    @Test
    void aMailCountedWhileTheNewsletterEndsStaysCounted() {
        properties.getNewsletters().setEnabled(false);
        try {
            Long delivery = pendingDelivery("sending");
            Long id = deliveries.findById(delivery).orElseThrow().getNewsletterId();
            Instant before = newsletters.findById(id).orElseThrow().getUpdatedAt();
            TransactionTemplate other = new TransactionTemplate(transactions);
            other.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            NewsletterDeliveryRepository counting =
                    mock(NewsletterDeliveryRepository.class, AdditionalAnswers.delegatesTo(deliveries));
            doReturn(List.of()).when(counting).findPendingForDispatch(any(), any());
            // Another instance records the last mail after this one has read the newsletter.
            doAnswer(call -> {
                other.executeWithoutResult(status -> newsletters.incrementSummarySent(id, Instant.now()));
                return 0L;
            }).when(counting).countByNewsletterIdAndStatusIn(eq(id), any());
            EscalatedProperties own = new EscalatedProperties();
            own.getNewsletters().setEnabled(true);
            new NewsletterDispatcher(own, newsletters, counting, templates, contacts, renderer,
                    mock(JavaMailSender.class), transactions).dispatchBatch();

            Newsletter ended = newsletters.findById(id).orElseThrow();
            assertThat(ended.getStatus()).isEqualTo("sent");
            assertThat(ended.getSentAt()).isNotNull();
            assertThat(ended.getSummarySent()).isEqualTo(1);
            assertThat(ended.getUpdatedAt()).isAfter(before);
            deliveries.deleteById(delivery);
        } finally {
            properties.getNewsletters().setEnabled(true);
        }
    }

    @Test
    void aMailThatWentOutStaysSentWhenALaterClaimFails() {
        // The scheduler shares these properties: it must not take the rows first.
        properties.getNewsletters().setEnabled(false);
        try {
            Long first = pendingDelivery("sending");
            Long second = pendingDelivery("sending");
            NewsletterDeliveryRepository failing =
                    mock(NewsletterDeliveryRepository.class, AdditionalAnswers.delegatesTo(deliveries));
            doReturn(List.of(deliveries.findById(first).orElseThrow(), deliveries.findById(second).orElseThrow()))
                    .when(failing).findPendingForDispatch(any(), any());
            doThrow(new IllegalStateException("lock timeout")).when(failing).claimPending(eq(second), any());
            JavaMailSender mailer = mock(JavaMailSender.class);
            when(mailer.createMimeMessage()).thenReturn(new MimeMessage((Session) null));
            EscalatedProperties own = new EscalatedProperties();
            own.getNewsletters().setEnabled(true);
            NewsletterDispatcher dispatcher = new NewsletterDispatcher(
                    own, newsletters, failing, templates, contacts, renderer, mailer, transactions);

            // Also when the caller has a transaction, which is rolled back.
            assertThatThrownBy(() -> new TransactionTemplate(transactions)
                    .executeWithoutResult(status -> dispatcher.dispatchBatch())).hasMessage("lock timeout");

            verify(mailer).send(any(MimeMessage.class));
            NewsletterDelivery sent = deliveries.findById(first).orElseThrow();
            assertThat(sent.getStatus()).isEqualTo("sent");
            assertThat(newsletters.findById(sent.getNewsletterId()).orElseThrow().getSummarySent()).isEqualTo(1);
            assertThat(deliveries.findById(second).orElseThrow().getStatus()).isEqualTo("pending");
            deliveries.deleteAllById(List.of(first, second));
        } finally {
            properties.getNewsletters().setEnabled(true);
        }
    }

    private Long pendingDelivery(String newsletterStatus) {
        Contact contact = new Contact();
        contact.setEmail(newsletterStatus + "-" + UUID.randomUUID() + "@example.com");
        contact.setName("Reader");
        contact = contacts.save(contact);
        NewsletterDelivery delivery = new NewsletterDelivery();
        delivery.setNewsletterId(newsletter(newsletterStatus, "Hi").getId());
        delivery.setContactId(contact.getId());
        delivery.setEmailAtSend(contact.getEmail());
        delivery.setStatus("pending");
        delivery.setTrackingToken((unique + UUID.randomUUID() + UUID.randomUUID()).replace("-", "").substring(0, 40));
        return deliveries.saveAndFlush(delivery).getId();
    }

    private static String encode(String url) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(url.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void clickLinksLeadOnlyWhereTheNewsletterLinks() throws Exception {
        // The theme's own link; the plain-text body renderer makes none.
        Newsletter newsletter = newsletter("sent", "Hi");
        Contact contact = new Contact();
        contact.setEmail("reader-" + unique + "@example.com");
        contact.setName("Reader");
        contact = contacts.save(contact);
        NewsletterDelivery delivery = new NewsletterDelivery();
        delivery.setNewsletterId(newsletter.getId());
        delivery.setContactId(contact.getId());
        delivery.setEmailAtSend(contact.getEmail());
        delivery.setStatus("sent");
        delivery.setTrackingToken((unique + UUID.randomUUID() + UUID.randomUUID()).replace("-", "").substring(0, 40));
        delivery = deliveries.save(delivery);
        String click = "/escalated/n/c/" + delivery.getTrackingToken();

        NewsletterRenderer.Options options = new NewsletterRenderer.Options();
        options.themesDir = "src/main/resources/templates/escalated/newsletter_themes";
        options.markdownToHtml = md -> "<a href=\"https://shop.example.com/sale\">Sale</a>";
        options.linkSigner = link -> "signed" + link.hashCode();
        NewsletterRenderer linking = new NewsletterRenderer(options);
        Matcher signed = Pattern.compile("\\?u=([^&\"]+)&amp;s=([^\"]+)\"")
                .matcher(linking.render(delivery, newsletter, contact, null));
        assertThat(signed.find()).isTrue();
        assertThat(signed.group(1)).isEqualTo(encode("https://shop.example.com/sale"));
        assertThat(linking.isSignedLink(delivery.getTrackingToken(), "https://shop.example.com/sale", signed.group(2))).isTrue();
        assertThat(linking.isSignedLink("another-token", "https://shop.example.com/sale", signed.group(2))).isFalse();
        assertThat(linking.isSignedLink(delivery.getTrackingToken(), "https://evil.example", signed.group(2))).isFalse();
        // Mail sent before links were signed.
        assertThat(linking.linksTo("https://shop.example.com/sale", delivery, newsletter, contact, null)).isTrue();
        assertThat(linking.linksTo("https://evil.example", delivery, newsletter, contact, null)).isFalse();

        for (String token : new String[] {click, "/escalated/n/c/unknown"}) {
            mvc.perform(get(token).param("u", encode("https://evil.example")))
                    .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));
            mvc.perform(get(token).param("u", encode("https://evil.example")).param("s", "00"))
                    .andExpect(status().isBadRequest()).andExpect(header().doesNotExist("Location"));
        }
        // An unsigned link to the newsletter's own unsubscribe page.
        String own = renderer.unsubscribeUrl(delivery);
        assertThat(renderer.linksTo(own, delivery, newsletter, contact, null)).isTrue();
        mvc.perform(get(click).param("u", encode(own)))
                .andExpect(status().isFound()).andExpect(header().string("Location", own));
    }

    @Test
    void aPreviewHasDirectLinks() throws Exception {
        String html = mvc.perform(post(ADMIN + "/preview").with(user(admin("newsletters.manage").getEmail()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"subject\":\"S\",\"body_markdown\":\"Hi\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("/escalated/n/u/").doesNotContain("/escalated/n/c/").doesNotContain("/escalated/n/o/");
    }
}
