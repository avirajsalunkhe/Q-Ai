package com.qai.notifications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class MailServiceTest {

    private static MailService mail(List<String> allowedDomains) {
        return new MailService(
            new MailProperties(
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                allowedDomains,
                null
            )
        );
    }

    @Test
    void normalizesAndDeduplicatesRecipients() {
        assertThat(
            mail(List.of()).recipients(
                List.of(
                    " Ops@Example.com ",
                    "ops@example.com",
                    "dev@example.org"
                )
            )
        ).containsExactly("ops@example.com", "dev@example.org");
    }

    @Test
    void rejectsMalformedAndTooManyRecipients() {
        MailService m = mail(List.of());
        for (String bad : List.of(
            "",
            "plain",
            "a@",
            "@x.io",
            "a b@x.io",
            "Name <a@x.io>",
            "a@x.io,b@x.io",
            "a@x.io\r\nBcc: c@x.io"
        )) {
            assertThatThrownBy(() -> m.recipients(List.of(bad)))
                .as(bad)
                .isInstanceOf(QaiException.class)
                .extracting(e -> ((QaiException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
        assertThatThrownBy(() -> m.recipients(List.of())).isInstanceOf(
            QaiException.class
        );
        assertThatThrownBy(() ->
            m.recipients(Collections.nCopies(11, "a@x.io"))
        ).isInstanceOf(QaiException.class);
    }

    @Test
    void enforcesTheDomainAllowlistIncludingSubdomains() {
        MailService m = mail(List.of(" Example.com "));
        assertThat(
            m.recipients(List.of("a@example.com", "b@eu.example.com"))
        ).hasSize(2);
        assertThatThrownBy(() ->
            m.recipients(List.of("a@notexample.com"))
        ).isInstanceOf(QaiException.class);
        assertThatThrownBy(() ->
            m.recipients(List.of("a@example.com.evil.io"))
        ).isInstanceOf(QaiException.class);
    }

    @Test
    void isOffWithoutHostAndRefusesToSend() {
        MailService m = mail(null);
        assertThat(m.available()).isFalse();
        assertThatThrownBy(() -> m.send(List.of("a@x.io"), "s", "t"))
            .isInstanceOf(QaiException.class)
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.SERVICE_UNAVAILABLE);
        m.sendAfterCommit("a@x.io", "s", "t"); // a no-op without SMTP
    }

    @Test
    void requiresASenderWhenEnabled() {
        assertThatThrownBy(() ->
            new MailService(
                new MailProperties(
                    "smtp.example.com",
                    null,
                    null,
                    null,
                    " ",
                    null,
                    null,
                    null,
                    null
                )
            )
        ).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void mailTextSummarisesTheEvent() throws Exception {
        var payload = new ObjectMapper().readTree(
            """
            {"topic":"TESTS_FAILED","title":"Tests failed","project":{"id":"p1"},
             "event":{"type":"execution.finished","occurredAt":"2026-12-11T10:00:00Z","message":"3 of 40 tests failed","runId":"r1"}}
            """
        );
        String text = NotificationDispatcher.mailText(
            payload,
            "Tests failed",
            "https://qai.example"
        );
        assertThat(text)
            .startsWith("Tests failed\n\n3 of 40 tests failed\n\n")
            .contains("Topic: TESTS_FAILED\n")
            .contains("Event: execution.finished at 2026-12-11T10:00:00Z\n")
            .contains("Project: p1\n")
            .contains("Run: r1\n")
            .contains("Open Q-AI: https://qai.example/notifications\n");
    }
}
