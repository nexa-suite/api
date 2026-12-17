package com.nexa.api.tenantaccessgovernance.iam.infrastructure.notification;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Duration;
import java.time.Instant;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SmtpPasswordResetDeliveryAdapterTests {
    @Test
    void rejectsDeliveryWhenSmtpIsUnavailable() {
        JavaMailSender sender = mock(JavaMailSender.class);
        var adapter = new SmtpPasswordResetDeliveryAdapter(sender, "", "no-reply@example.test",
                "https://platform.example.test/reset-password", "https://portal.example.test/reset-password",
                "", "", Duration.ofSeconds(5), false);

        assertThatThrownBy(() -> adapter.sendPasswordChanged("member@example.test", "PLATFORM"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("SMTP security email delivery is not configured");
        verifyNoInteractions(sender);
    }

    @Test
    void workforceInvitationKeepsTheTokenInTheFragmentAndUsesPlatform() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);
        var adapter = new SmtpPasswordResetDeliveryAdapter(sender, "smtp.example", "no-reply@example.test",
                "https://platform.example.test/reset-password", "https://portal.example.test/reset-password",
                "", "", Duration.ofSeconds(5), true);

        adapter.sendInvitation("member@example.test", "A member", "sample-token",
                Instant.parse("2026-12-02T20:00:00Z"));

        verify(sender).send(message);
        assertThat(message.getContent().toString())
                .contains("https://platform.example.test/accept-invitation#token=sample-token")
                .doesNotContain("portal.example.test", "?token=");
    }

    @Test
    void buyerResetLinkUsesFragmentForToken() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);
        var adapter = new SmtpPasswordResetDeliveryAdapter(sender, "smtp.example", "no-reply@example.test",
                "http://localhost:4200/reset-password", "http://localhost:4200/reset-password",
                "", "",
                Duration.ofSeconds(5), true);

        adapter.sendReset("buyer@example.test", "PORTAL", "sample-token", Instant.parse("2026-10-29T20:00:00Z"));

        verify(sender).send(message);
        assertThat(message.getContent().toString())
                .contains("http://localhost:4200/reset-password#token=sample-token")
                .doesNotContain("?token=");
    }

    @Test
    void platformResetLinkUsesConfiguredPlatformDestination() throws Exception {
        JavaMailSender sender = mock(JavaMailSender.class);
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(message);
        var adapter = new SmtpPasswordResetDeliveryAdapter(sender, "smtp.example", "no-reply@example.test",
                "https://platform.example.test/reset-password", "https://portal.example.test/reset-password",
                "", "",
                Duration.ofSeconds(5), true);

        adapter.sendReset("member@example.test", "PLATFORM", "sample-token", Instant.parse("2026-10-29T20:00:00Z"));

        verify(sender).send(message);
        assertThat(message.getContent().toString())
                .contains("https://platform.example.test/reset-password#token=sample-token")
                .doesNotContain("portal.example.test", "?token=");
    }
}
