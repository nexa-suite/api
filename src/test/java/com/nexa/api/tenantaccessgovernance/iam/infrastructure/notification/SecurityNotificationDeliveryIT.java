package com.nexa.api.tenantaccessgovernance.iam.infrastructure.notification;

import com.nexa.api.support.PostgresIntegrationSupport;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

@EnabledIfSystemProperty(named = "nexa.integration.enabled", matches = "true")
@Transactional
class SecurityNotificationDeliveryIT extends PostgresIntegrationSupport {
    @Autowired
    private JdbcSecurityNotificationOutboxAdapter outbox;

    @Test
    void outboxPreservesUnsentMailAndPurgesExpiredOrAcceptedPayloads() throws Exception {
        Instant now = Instant.now();
        String accepted = "mail-accepted-" + uuid() + "@example.test";
        String expired = "mail-expired-" + uuid() + "@example.test";
        String pending = "mail-pending-" + uuid() + "@example.test";

        outbox.enqueueInvitation(accepted, "Nexa member", "synthetic-invitation", now.plusSeconds(900));
        outbox.enqueuePasswordReset(expired, "PORTAL", "synthetic-expired", now);
        outbox.enqueuePasswordChanged(pending, "PORTAL");
        isolateDueMessages(accepted, expired, pending);

        var sender = mock(JavaMailSender.class);
        MimeMessage first = new MimeMessage(Session.getInstance(new Properties()));
        MimeMessage second = new MimeMessage(Session.getInstance(new Properties()));
        when(sender.createMimeMessage()).thenReturn(first, second);
        doThrow(new MailSendException("Synthetic transport unavailable")).when(sender).send(second);
        var delivery = new SmtpPasswordResetDeliveryAdapter(sender, "smtp.test", "noreply@example.test",
                "https://platform.example.test/reset-password", "https://buyer.example.test/reset-password",
                "", "", Duration.ofSeconds(5), true);

        new SecurityNotificationOutboxWorker(jdbc, outbox, delivery, Clock.fixed(now, ZoneOffset.UTC), 8).deliverPending();

        assertThat(status(accepted)).isEqualTo("SENT");
        assertThat(payload(accepted)).isEmpty();
        assertThat(status(expired)).isEqualTo("DEAD_LETTER");
        assertThat(payload(expired)).isEmpty();
        assertThat(jdbc.queryForObject("select last_error_code from iam.security_notification_outbox where recipient=?",
                String.class, expired)).isEqualTo("LINK_EXPIRED");
        assertThat(status(pending)).isEqualTo("PENDING");
        assertThat(payload(pending)).isNotBlank();
        assertThat(first.getContent().toString()).contains("#token=synthetic-invitation");
        verify(sender, org.mockito.Mockito.times(2)).createMimeMessage();
        verify(sender).send(first);
        verify(sender).send(second);
        verifyNoMoreInteractions(sender);
    }

    @Test
    void deliversAnInvitationToTheLocalSmtpCaptureServer() {
        try (var mailpit = new GenericContainer<>("axllent/mailpit:v1.26.0")
                .withExposedPorts(1025)
                .withCreateContainerCmdModifier(command -> command.getHostConfig().withPortBindings(
                        new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", 0), new ExposedPort(1025))))) {
            mailpit.start();
            var sender = new JavaMailSenderImpl();
            sender.setHost(mailpit.getHost());
            sender.setPort(mailpit.getMappedPort(1025));
            sender.getJavaMailProperties().setProperty("mail.smtp.connectiontimeout", "5000");
            sender.getJavaMailProperties().setProperty("mail.smtp.timeout", "5000");
            sender.getJavaMailProperties().setProperty("mail.smtp.writetimeout", "5000");
            var delivery = new SmtpPasswordResetDeliveryAdapter(sender, mailpit.getHost(), "noreply@example.test",
                    "https://platform.example.test/reset-password", "https://buyer.example.test/reset-password",
                    "", "", Duration.ofSeconds(5), true);
            String recipient = "smtp-capture-" + UUID.randomUUID() + "@example.test";
            outbox.enqueueInvitation(recipient, "Synthetic member", "synthetic-invitation", Instant.now().plusSeconds(900));
            isolateDueMessages(recipient);

            new SecurityNotificationOutboxWorker(jdbc, outbox, delivery, Clock.systemUTC(), 8).deliverPending();

            assertThat(status(recipient)).isEqualTo("SENT");
            assertThat(payload(recipient)).isEmpty();
        }
    }

    private void isolateDueMessages(String... recipients) {
        jdbc.update("""
                update iam.security_notification_outbox
                set next_attempt_at=current_timestamp + interval '1 day',
                    lease_until=case when status='PROCESSING' then current_timestamp + interval '1 day' else lease_until end
                where status in ('PENDING', 'PROCESSING')
                """);
        for (int index = 0; index < recipients.length; index++) {
            jdbc.update("""
                    update iam.security_notification_outbox
                    set next_attempt_at=current_timestamp, created_at=current_timestamp + (? * interval '1 millisecond')
                    where recipient=?
                    """, index, recipients[index]);
        }
    }

    private String status(String recipient) {
        return jdbc.queryForObject("select status from iam.security_notification_outbox where recipient=?", String.class, recipient);
    }

    private String payload(String recipient) {
        return jdbc.queryForObject("select payload_ciphertext from iam.security_notification_outbox where recipient=?", String.class, recipient);
    }
}
