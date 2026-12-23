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
import java.util.Objects;

/**
 * SMTP-backed email verification sender using Spring Mail ({@link JavaMailSender}).
 * Sends a multipart MIME email containing both a responsive OBSTRIX-branded HTML template
 * and a clean plaintext fallback.
 */
@Component
class SmtpEmailVerificationSender implements EmailVerificationEmailSender {

    private final JavaMailSender mailSender;
    private final EmailVerificationProperties properties;

    SmtpEmailVerificationSender(JavaMailSender mailSender,
                                EmailVerificationProperties properties) {
        this.mailSender = Objects.requireNonNull(mailSender, "mailSender must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    @Override
    public void sendVerificationEmail(String recipientEmail, String verificationUrl, Duration tokenTtl) {
        Objects.requireNonNull(recipientEmail, "recipientEmail must not be null");
        Objects.requireNonNull(verificationUrl, "verificationUrl must not be null");
        Objects.requireNonNull(tokenTtl, "tokenTtl must not be null");

        long expiryMinutes = Math.max(1L, tokenTtl.toMinutes());
        String subject = "Verify your email and set your password — OBSTRIX";
        String textBody = buildPlainTextBody(verificationUrl, expiryMinutes);
        String htmlBody = buildHtmlBody(verificationUrl, expiryMinutes);

        try {
            MimeMessage message = mailSender.createMimeMessage();
            MimeMessageHelper helper = new MimeMessageHelper(
                    message, MimeMessageHelper.MULTIPART_MODE_MIXED_RELATED, StandardCharsets.UTF_8.name());
            helper.setFrom(new InternetAddress(
                    properties.getFromAddress(), properties.getFromName(), StandardCharsets.UTF_8.name()));
            helper.setTo(recipientEmail);
            helper.setSubject(subject);
            helper.setText(textBody, htmlBody);
            mailSender.send(message);
        } catch (MessagingException | UnsupportedEncodingException | MailException ex) {
            // Never propagate message contents or verification URLs in exception messages/logs.
            throw new EmailDeliveryException("Failed to deliver verification email via SMTP.", ex);
        }
    }

    private static String buildPlainTextBody(String verificationUrl, long expiryMinutes) {
        return """
                Verify your email and finish setting up OBSTRIX

                Please confirm that you own this email address and choose your password by opening the link below:

                %s

                This single-use link expires in %d minutes.
                Opening the link will take you to a confirmation screen where you set your password.

                If you did not request an OBSTRIX account, you can safely ignore this email.
                No password or storage access is active until you verify ownership.
                """.formatted(verificationUrl, expiryMinutes);
    }

    private static String buildHtmlBody(String verificationUrl, long expiryMinutes) {
        String safeUrl = HtmlUtils.htmlEscape(verificationUrl);
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="UTF-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1.0">
                  <title>Verify your email — OBSTRIX</title>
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
                              <h1 style="margin:0 0 12px 0;font-size:20px;line-height:1.3;color:#1F161A;">Verify your email &amp; set your password</h1>
                              <p style="margin:0 0 18px 0;font-size:14px;line-height:1.6;color:#4D3B43;">
                                Confirm ownership of this email address to choose your password and complete your OBSTRIX registration.
                              </p>
                              <table role="presentation" cellpadding="0" cellspacing="0" border="0" style="margin:24px 0;">
                                <tr>
                                  <td align="center" style="border-radius:8px;background-color:#3B1D2A;">
                                    <a href="%s" target="_blank" rel="noopener noreferrer" style="display:inline-block;padding:12px 24px;font-size:14px;font-weight:600;color:#F7F2F4;text-decoration:none;border-radius:8px;">
                                      Verify email &amp; set password
                                    </a>
                                  </td>
                                </tr>
                              </table>
                              <p style="margin:0 0 10px 0;font-size:12px;line-height:1.5;color:#6E5761;">
                                This single-use link expires in <strong>%d minutes</strong>. No usable password exists until you complete this step.
                              </p>
                              <p style="margin:0 0 18px 0;font-size:12px;line-height:1.5;color:#6E5761;word-break:break-all;">
                                If the button does not work, copy and paste this link into your browser:<br>
                                <a href="%s" style="color:#6D324C;text-decoration:underline;">%s</a>
                              </p>
                              <hr style="border:none;border-top:1px solid #EFE6EA;margin:20px 0;">
                              <p style="margin:0;font-size:12px;line-height:1.5;color:#7B666F;">
                                If you did not create an OBSTRIX account, you can safely ignore this message. No storage access is granted until verification completes.
                              </p>
                            </td>
                          </tr>
                        </table>
                      </td>
                    </tr>
                  </table>
                </body>
                </html>
                """.formatted(safeUrl, expiryMinutes, safeUrl, safeUrl);
    }

    static final class EmailDeliveryException extends RuntimeException {
        EmailDeliveryException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
