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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Objects;

/**
 * SMTP notification sender for sign-in and bulk session-revocation security alerts.
 * Intentionally omits one-click revocation links and any session/auth identifiers.
 */
@Component
class SmtpSessionNotificationSender implements SessionNotificationSender {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final JavaMailSender mailSender;
    private final EmailVerificationProperties mailIdentity;

    SmtpSessionNotificationSender(JavaMailSender mailSender,
                                  EmailVerificationProperties mailIdentity) {
        this.mailSender = Objects.requireNonNull(mailSender);
        this.mailIdentity = Objects.requireNonNull(mailIdentity);
    }

    @Override
    public void sendNewSignInAlert(String recipientEmail,
                                   String deviceLabel,
                                   String authMethodLabel,
                                   String maskedIp,
                                   Instant occurredAt) {
        String formattedTime = UTC_FMT.format(occurredAt);
        String subject = "New sign-in to your OBSTRIX account";
        String text = """
                OBSTRIX Security Alert: New sign-in detected

                Device: %s
                Method: %s
                IP range: %s
                Time: %s

                If this was you, no action is needed.
                If you do not recognize this sign-in, open OBSTRIX Security Settings to review and revoke active devices and change your password.
                """.formatted(deviceLabel, authMethodLabel, maskedIp, formattedTime);
        String detailsHtml = """
                <p style="margin:0 0 8px 0;font-size:13px;color:#4D3B43;"><strong>Device:</strong> %s</p>
                <p style="margin:0 0 8px 0;font-size:13px;color:#4D3B43;"><strong>Method:</strong> %s</p>
                <p style="margin:0 0 8px 0;font-size:13px;color:#4D3B43;"><strong>IP range:</strong> %s</p>
                <p style="margin:0 0 18px 0;font-size:13px;color:#4D3B43;"><strong>Time:</strong> %s</p>
                """.formatted(
                HtmlUtils.htmlEscape(deviceLabel),
                HtmlUtils.htmlEscape(authMethodLabel),
                HtmlUtils.htmlEscape(maskedIp),
                HtmlUtils.htmlEscape(formattedTime));
        sendHtml(recipientEmail, subject, "New sign-in detected", detailsHtml, text);
    }

    @Override
    public void sendBulkRevocationAlert(String recipientEmail,
                                        String actionSummary,
                                        int revokedCount,
                                        String maskedIp,
                                        Instant occurredAt) {
        String formattedTime = UTC_FMT.format(occurredAt);
        String subject = "Security alert: " + actionSummary + " — OBSTRIX";
        String text = """
                OBSTRIX Security Notification: %s

                Sessions revoked: %d
                Requested from IP range: %s
                Time: %s

                If you did not perform this action, change your password immediately and review your two-factor authentication settings.
                """.formatted(actionSummary, revokedCount, maskedIp, formattedTime);
        String detailsHtml = """
                <p style="margin:0 0 8px 0;font-size:13px;color:#4D3B43;"><strong>Sessions revoked:</strong> %d</p>
                <p style="margin:0 0 8px 0;font-size:13px;color:#4D3B43;"><strong>IP range:</strong> %s</p>
                <p style="margin:0 0 18px 0;font-size:13px;color:#4D3B43;"><strong>Time:</strong> %s</p>
                """.formatted(
                revokedCount,
                HtmlUtils.htmlEscape(maskedIp),
                HtmlUtils.htmlEscape(formattedTime));
        sendHtml(recipientEmail, subject, actionSummary, detailsHtml, text);
    }

    private void sendHtml(String recipientEmail,
                          String subject,
                          String heading,
                          String detailsHtml,
                          String plainText) {
        String html = """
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
                              <span style="display:block;font-size:12px;color:#D8C4CC;margin-top:4px;">Device &amp; Session Security</span>
                            </td>
                          </tr>
                          <tr>
                            <td style="padding:28px;">
                              <h1 style="margin:0 0 14px 0;font-size:20px;line-height:1.3;color:#1F161A;">%s</h1>
                              %s
                              <hr style="border:none;border-top:1px solid #EFE6EA;margin:20px 0;">
                              <p style="margin:0;font-size:12px;line-height:1.5;color:#7B666F;">
                                For your security, OBSTRIX never includes one-click revocation links in email.
                                If you do not recognize this activity, sign in directly and review <strong>Security &rarr; Devices &amp; Sessions</strong>.
                              </p>
                            </td>
                          </tr>
                        </table>
                      </td>
                    </tr>
                  </table>
                </body>
                </html>
                """.formatted(
                HtmlUtils.htmlEscape(heading),
                HtmlUtils.htmlEscape(heading),
                detailsHtml);
        try {
            MimeMessage msg = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    msg, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(
                    mailIdentity.getFromAddress(), mailIdentity.getFromName(), StandardCharsets.UTF_8.name()));
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(plainText, html);
            mailSender.send(msg);
        } catch (MessagingException | UnsupportedEncodingException | MailException ex) {
            throw new IllegalStateException("SMTP session notification failed.", ex);
        }
    }
}
