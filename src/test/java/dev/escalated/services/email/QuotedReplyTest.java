package dev.escalated.services.email;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Cutting quoted history off emailed replies, with escalated-laravel's fixtures (real Gmail,
 * Outlook and Apple Mail bodies; the CRLF line endings are kept on purpose).
 */
class QuotedReplyTest {

    static String fixture(String name) {
        try (InputStream in = QuotedReplyTest.class.getResourceAsStream("/fixtures/email-replies/" + name)) {
            if (in == null) {
                throw new IllegalStateException("Missing fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Arguments> plainTextReplies() {
        return Stream.of(
                Arguments.of("gmail.txt", "I've reset the printer queue. Can you try again and let me know?\n\nDana"),
                Arguments.of("apple-ios.txt", "Thanks, that fixed it.\n\nSent from my iPhone"),
                Arguments.of("apple-macos.txt", "Will do, I'll send the label today."),
                Arguments.of("outlook.txt", "Hi Sam,\n\nThe replacement ships Monday.\n\nRegards,\nDana Agent"),
                Arguments.of("outlook-original-message.txt", "Approved, go ahead with the refund."));
    }

    @ParameterizedTest
    @MethodSource("plainTextReplies")
    void keepsOnlyTheNewTextOfAPlainTextReply(String fixture, String expected) {
        assertThat(QuotedReply.stripText(fixture(fixture))).isEqualTo(expected);
    }

    @Test
    void theFixturesKeepTheirMailLineEndings() {
        assertThat(fixture("gmail.txt")).contains("\r\n");
        assertThat(fixture("outlook.txt")).contains("\r\n");
    }

    @Test
    void cutsAtTheMarkerLineAlone() {
        assertThat(QuotedReply.stripText("Sounds good.\n\n##- Reply above this line -##\nOld text")).isEqualTo("Sounds good.");
        assertThat(QuotedReply.stripText("Ja.\n> ##- Oberhalb dieser Zeile antworten -##\n> Alt")).isEqualTo("Ja.");
        assertThat(QuotedReply.markerLine()).isEqualTo("##- Reply above this line -##");
    }

    @Test
    void leavesABodyWithoutQuotedHistoryUnchanged() {
        String body = "Line one\n\nOn second thought, keep it open.\nThanks";

        assertThat(QuotedReply.stripText(body)).isEqualTo(body);
    }

    @Test
    void keepsTheWholeBodyWhenNothingIsAboveTheQuoteUnlessToldNotTo() {
        String body = "On Tue, Dec 9, 2026 at 10:15 AM Acme <a@b.c> wrote:\n> old\n\nMy answer below the quote.";

        assertThat(QuotedReply.stripText(body)).isEqualTo(body);
        assertThat(QuotedReply.stripText(body, false)).isEmpty();
    }

    static Stream<Arguments> htmlReplies() {
        return Stream.of(
                Arguments.of("gmail.html", List.of("<b>Can you try again</b>", "Dana"),
                        List.of("gmail_quote", "wrote:", "Reply above this line", "still smoking")),
                Arguments.of("outlook.html", List.of("<i>Monday</i>", "Dana"),
                        List.of("From:", "divRplyFwdMsg", "Reply above this line", "ESC-00042")),
                Arguments.of("apple.html", List.of("<u>fixed</u>", "Sent from my iPhone"),
                        List.of("wrote:", "blockquote", "Reply above this line")));
    }

    @ParameterizedTest
    @MethodSource("htmlReplies")
    void keepsTheFormattingAboveTheCutInAnHtmlReply(String fixture, List<String> kept, List<String> removed) {
        String html = QuotedReply.stripHtml(fixture(fixture));

        for (String fragment : kept) {
            assertThat(html).contains(fragment);
        }
        for (String fragment : removed) {
            assertThat(html).doesNotContain(fragment);
        }
    }

    @Test
    void closesTheElementsStillOpenAtTheCut() {
        assertThat(QuotedReply.stripHtml("<div><p>New text</p><div class=\"gmail_quote\">Old</div></div>"))
                .isEqualTo("<div><p>New text</p></div>");
    }

    @Test
    void anHtmlReplyWithNothingAboveTheQuoteIsEmptyOnlyWhenAsked() {
        String html = "<blockquote type=\"cite\">On Mon, Dana wrote:<br>Old</blockquote><p>Below</p>";

        assertThat(QuotedReply.stripHtml(html)).isEqualTo(html);
        assertThat(QuotedReply.stripHtml(html, false)).isEmpty();
    }
}
