package com.objectstorage.identity;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * SMTP-backed sender for OBSTRIX password reset emails and security change notifications.
 * Never exposes tokens, URLs, passwords, or recipient addresses in exceptions or logs.
 */
@Component
class SmtpPasswordResetSender implements PasswordResetEmailSender {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final JavaMailSender mailSender;
    private final EmailVerificationProperties mailIdentity;

    SmtpPasswordResetSender(JavaMailSender mailSender,
                            EmailVerificationProperties mailIdentity) {
        this.mailSender = Objects.requireNonNull(mailSender, "mailSender must not be null");
        this.mailIdentity = Objects.requireNonNull(mailIdentity, "mailIdentity must not be null");
    }

    @Override
    public void sendPasswordResetEmail(String recipientEmail, String resetUrl, Duration tokenTtl) {
        Objects.requireNonNull(recipientEmail);
        Objects.requireNonNull(resetUrl);
        Objects.requireNonNull(tokenTtl);
        long minutes = Math.max(1L, tokenTtl.toMinutes());
        String subject = "Reset your password — OBSTRIX";
        String text = """
                Reset your OBSTRIX password

                We received a request to reset the password for your OBSTRIX account.
                Open the single-use link below to choose a new password:

                %s

                This link expires in %d minutes.
                If you did not request a password reset, you can safely ignore this email.
                Your existing password remains unchanged unless you complete this step.
                """.formatted(resetUrl, minutes);
        String html = wrapCard(
                "Reset your password",
                """
                        <p style="margin:0 0 18px 0;font-size:14px;line-height:1.6;color:#4D3B43;">
                          We received a request to reset the password for your OBSTRIX account. Use the button below to choose a new password.
                        </p>
                        <table role="presentation" cellpadding="0" cellspacing="0" border="0" style="margin:24px 0;">
                          <tr>
                            <td align="center" style="border-radius:8px;background-color:#3B1D2A;">
                              <a href="%s" target="_blank" rel="noopener noreferrer" style="display:inline-block;padding:12px 24px;font-size:14px;font-weight:600;color:#F7F2F4;text-decoration:none;border-radius:8px;">
                                Reset password
                              </a>
                            </td>
                          </tr>
                        </table>
                        <p style="margin:0 0 10px 0;font-size:12px;line-height:1.5;color:#6E5761;">
                          This single-use link expires in <strong>%d minutes</strong>. All existing sessions will be signed out after you set a new password.
                        </p>
                        <p style="margin:0 0 18px 0;font-size:12px;line-height:1.5;color:#6E5761;word-break:break-all;">
                          If the button does not work, copy and paste this link:<br>
                          <a href="%s" style="color:#6D324C;text-decoration:underline;">%s</a>
                        </p>
                        <hr style="border:none;border-top:1px solid #EFE6EA;margin:20px 0;">
                        <p style="margin:0;font-size:12px;line-height:1.5;color:#7B666F;">
                          If you did not request this reset, you can safely ignore this email. Your password has not been changed.
                        </p>
                        """.formatted(
                        HtmlUtils.htmlEscape(resetUrl),
                        minutes,
                        HtmlUtils.htmlEscape(resetUrl),
                        HtmlUtils.htmlEscape(resetUrl)));
        sendMime(recipientEmail, subject, text, html);
    }

    @Override
    public void sendPasswordChangedNotification(String recipientEmail, Instant changedAt) {
        Objects.requireNonNull(recipientEmail);
        Objects.requireNonNull(changedAt);
        String formattedTime = UTC_FMT.format(changedAt);
        String subject = "Your OBSTRIX password was changed";
        String text = """
                Your OBSTRIX password was changed

                This is a security notification confirming that your OBSTRIX account password was updated on %s.
                All active sessions have been signed out automatically.

                If you did not make this change, contact your OBSTRIX administrator immediately.
                """.formatted(formattedTime);
        String html = wrapCard(
                "Password changed",
                """
                        <p style="margin:0 0 16px 0;font-size:14px;line-height:1.6;color:#4D3B43;">
                          This security notice confirms that the password for your OBSTRIX account was changed on <strong>%s</strong>.
                        </p>
                        <p style="margin:0 0 16px 0;font-size:13px;line-height:1.6;color:#6E5761;">
                          For your protection, all previously active sessions have been signed out.
                        </p>
                        <hr style="border:none;border-top:1px solid #EFE6EA;margin:20px 0;">
                        <p style="margin:0;font-size:12px;line-height:1.5;color:#7B666F;">
                          If you did not authorize this change, contact your OBSTRIX administrator immediately.
                        </p>
                        """.formatted(HtmlUtils.htmlEscape(formattedTime)));
        sendMime(recipientEmail, subject, text, html);
    }

    private void sendMime(String recipientEmail, String subject, String textBody, String htmlBody) {
        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(
                    mailIdentity.getFromAddress(), mailIdentity.getFromName(), StandardCharsets.UTF_8.name()));
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(textBody, htmlBody);
            mailSender.send(message);
        } catch (MessagingException | UnsupportedEncodingException | MailException ex) {
            throw new IllegalStateException("SMTP password recovery mail delivery failed.", ex);
        }
    }

    private static String wrapCard(String heading, String innerHtml) {
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <title>%s — OBSTRIX</title>
                </head>
                <body style="margin:0;padding:0;background-color:#F7F2F4;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;color:#1F161A;">
                  <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="background-color:#F7F2F4;padding:32px 16px;">
                    <tr>
                      <td align="center">
                        <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="max-width:520px;background-color:#FFFFFF;border:1px solid #E5D9DE;border-radius:14px;overflow:hidden;">
                          <tr>
                            <td style="background-color:#3B1D2A;padding:24px 28px;">
                              <span style="font-size:18px;font-weight:700;letter-spacing:0.14em;color:#F7F2F4;">OBSTRIX</span>
                              <span style="display:block;font-size:12px;color:#D8C4CC;margin-top:4px;">Private Cloud Object Storage</span>
                            </td>
                          </tr>
                          <tr>
                            <td style="padding:28px;">
                              <h1 style="margin:0 0 12px 0;font-size:20px;line-height:1.3;color:#1F161A;">%s</h1>
                              %s
                            </td>
                          </tr>
                        </table>
                      </td>
                    </tr>
                  </table>
                </body>
                </html>
                """.formatted(HtmlUtils.htmlEscape(heading), HtmlUtils.htmlEscape(heading), innerHtml);
    }
}
