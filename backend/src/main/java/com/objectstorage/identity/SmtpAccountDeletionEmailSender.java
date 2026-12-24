package com.objectstorage.identity;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * SMTP implementation of {@link AccountDeletionEmailSender} reusing Spring Mail and Mailpit.
 * Never logs raw tokens, URLs, passwords, or recipient email addresses.
 */
@Component
public class SmtpAccountDeletionEmailSender implements AccountDeletionEmailSender {

    private static final Logger log = LoggerFactory.getLogger(SmtpAccountDeletionEmailSender.class);
    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final EmailVerificationProperties mailIdentity;

    SmtpAccountDeletionEmailSender(ObjectProvider<JavaMailSender> mailSenderProvider,
                                   EmailVerificationProperties mailIdentity) {
        this.mailSenderProvider = Objects.requireNonNull(mailSenderProvider);
        this.mailIdentity = Objects.requireNonNull(mailIdentity);
    }

    @Override
    public void sendDeletionScheduled(String toEmail, Instant purgeAfter) {
        String deadline = UTC_FMT.format(purgeAfter);
        String subject = "OBSTRIX account deletion scheduled";
        String text = """
                Your OBSTRIX account deletion request has been confirmed.

                All active sessions, pending MFA challenges, and sharing links have been revoked immediately.
                Your files and account data will be permanently deleted after:
                %s

                If you change your mind before this deadline, use the "Recover Account" option on the OBSTRIX sign-in page.
                """.formatted(deadline);
        String html = wrapHtml("Account deletion scheduled",
                "<p>Your OBSTRIX account deletion request has been confirmed.</p>"
                        + "<p>All active sessions, pending MFA challenges, and sharing links have been revoked immediately.</p>"
                        + "<p><strong>Permanent deletion deadline:</strong> " + escape(deadline) + "</p>"
                        + "<p>If you change your mind before this deadline, use <strong>Recover Account</strong> on the sign-in page.</p>");
        send(toEmail, subject, text, html);
    }

    @Override
    public void sendRecoveryLink(String toEmail, String recoveryUrl, Instant expiresAt) {
        String expiry = UTC_FMT.format(expiresAt);
        String subject = "Recover your OBSTRIX account";
        String text = """
                A request was received to recover your pending-deletion OBSTRIX account.

                Open the single-use recovery link below to verify your email, set a new password, and restore your account:
                %s

                This link expires at %s. If you did not request recovery, you can safely ignore this message.
                """.formatted(recoveryUrl, expiry);
        String html = wrapHtml("Recover your OBSTRIX account",
                "<p>A request was received to recover your pending-deletion OBSTRIX account.</p>"
                        + "<p style=\"margin:24px 0\"><a href=\"" + escape(recoveryUrl) + "\" "
                        + "style=\"background:#3B1D2A;color:#ffffff;padding:12px 22px;border-radius:8px;text-decoration:none;font-weight:600\">"
                        + "Recover Account</a></p>"
                        + "<p style=\"font-size:12px;color:#666\">This single-use link expires at " + escape(expiry) + ".</p>");
        send(toEmail, subject, text, html);
    }

    @Override
    public void sendAccountRecovered(String toEmail) {
        String subject = "Your OBSTRIX account has been recovered";
        String text = """
                Your OBSTRIX account has been successfully recovered and reactivated.

                Your files, versions, and storage quota remain intact.
                Previously revoked sessions and sharing links were not restored for your security.
                Sign in with your new password (and authenticator code if 2FA is enabled).
                """;
        String html = wrapHtml("Account recovered",
                "<p>Your OBSTRIX account has been successfully recovered and reactivated.</p>"
                        + "<p>Your files, versions, and storage quota remain intact. Previously revoked sessions and sharing links were <strong>not</strong> restored.</p>");
        send(toEmail, subject, text, html);
    }

    private void send(String toEmail, String subject, String textBody, String htmlBody) {
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (mailSender == null) {
            log.warn("Account deletion email skipped: JavaMailSender not configured.");
            return;
        }
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(message, true, StandardCharsets.UTF_8.name());
            helper.setFrom(mailIdentity.getFromAddress(), mailIdentity.getFromName());
            helper.setTo(toEmail);
            helper.setSubject(subject);
            helper.setText(textBody, htmlBody);
            mailSender.send(message);
        } catch (MailException | MessagingException | UnsupportedEncodingException ex) {
            log.warn("Account deletion email delivery failed (type={})", ex.getClass().getSimpleName());
        }
    }

    private static String wrapHtml(String heading, String innerHtml) {
        return "<!doctype html><html><body style=\"font-family:Arial,sans-serif;background:#f7f5f6;padding:24px;color:#1f161a\">"
                + "<div style=\"max-width:520px;margin:0 auto;background:#ffffff;border:1px solid #e5dce0;border-radius:12px;padding:28px\">"
                + "<div style=\"font-size:13px;font-weight:700;letter-spacing:0.12em;color:#3B1D2A;margin-bottom:12px\">OBSTRIX</div>"
                + "<h1 style=\"font-size:20px;margin:0 0 12px\">" + escape(heading) + "</h1>"
                + innerHtml
                + "<hr style=\"border:none;border-top:1px solid #eee;margin:24px 0 12px\"/>"
                + "<p style=\"font-size:11px;color:#888;margin:0\">OBSTRIX Object Storage Security Notification</p>"
                + "</div></body></html>";
    }

    private static String escape(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}
