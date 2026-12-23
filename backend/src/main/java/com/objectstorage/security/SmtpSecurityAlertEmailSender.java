package com.objectstorage.security;

import com.objectstorage.identity.EmailVerificationProperties;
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

@Component
class SmtpSecurityAlertEmailSender implements SecurityAlertEmailSender {

    private static final DateTimeFormatter UTC_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    private final JavaMailSender mailSender;
    private final EmailVerificationProperties mailIdentity;

    SmtpSecurityAlertEmailSender(JavaMailSender mailSender, EmailVerificationProperties mailIdentity) {
        this.mailSender = Objects.requireNonNull(mailSender);
        this.mailIdentity = Objects.requireNonNull(mailIdentity);
    }

    @Override
    public void sendSecurityAlert(String recipientEmail, String subject, String severity, String summary, Instant createdAt) {
        String timeStr = UTC_FMT.format(createdAt);
        String text = """
                OBSTRIX Security Alert [%s]

                %s

                Time: %s

                Sign in directly to OBSTRIX to review your notifications and Security Settings.
                """.formatted(severity, summary, timeStr);
        String html = """
                <!doctype html>
                <html lang="en">
                <head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1.0"></head>
                <body style="margin:0;padding:0;background:#F7F2F4;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#1F161A;">
                  <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="padding:32px 16px;">
                    <tr><td align="center">
                      <table role="presentation" width="100%%" cellpadding="0" cellspacing="0" border="0" style="max-width:520px;background:#FFFFFF;border:1px solid #E5D9DE;border-radius:14px;overflow:hidden;">
                        <tr><td style="background:#3B1D2A;padding:20px 26px;">
                          <span style="font-size:17px;font-weight:700;letter-spacing:0.14em;color:#F7F2F4;">OBSTRIX</span>
                          <span style="display:block;font-size:11px;color:#D8C4CC;margin-top:4px;">Security Alert &middot; %s</span>
                        </td></tr>
                        <tr><td style="padding:26px;">
                          <h1 style="margin:0 0 12px 0;font-size:18px;color:#1F161A;">%s</h1>
                          <p style="margin:0 0 16px 0;font-size:14px;line-height:1.55;color:#4D3B43;">%s</p>
                          <p style="margin:0 0 16px 0;font-size:12px;color:#6E5761;">Time: <strong>%s</strong></p>
                          <hr style="border:none;border-top:1px solid #EFE6EA;margin:18px 0;">
                          <p style="margin:0;font-size:12px;color:#7B666F;">For your security, OBSTRIX omits sensitive tokens, raw IPs, filenames, and one-click action links from email alerts.</p>
                        </td></tr>
                      </table>
                    </td></tr>
                  </table>
                </body>
                </html>
                """.formatted(
                HtmlUtils.htmlEscape(severity),
                HtmlUtils.htmlEscape(subject),
                HtmlUtils.htmlEscape(summary),
                HtmlUtils.htmlEscape(timeStr));
        try {
            MimeMessage msg = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    msg, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(
                    mailIdentity.getFromAddress(), mailIdentity.getFromName(), StandardCharsets.UTF_8.name()));
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(text, html);
            mailSender.send(msg);
        } catch (MessagingException | UnsupportedEncodingException | MailException ex) {
            throw new IllegalStateException("SMTP security alert delivery failed.", ex);
        }
    }
}
