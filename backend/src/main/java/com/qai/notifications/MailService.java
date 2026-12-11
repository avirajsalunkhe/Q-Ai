package com.qai.notifications;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import jakarta.annotation.PreDestroy;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Plain-text e-mail over SMTP. The sender is built only when {@code qai.mail.host} is set; it is deliberately not a
 * Spring {@code JavaMailSender} bean, so an unreachable SMTP server never marks the backend unhealthy. Notification
 * e-mails go through the delivery outbox (retries, DEAD); account e-mails are sent after the requesting transaction
 * commits, on one background thread, so a request's response time does not reveal whether an account exists.
 */
@Service
public class MailService {

    private static final Logger log = LoggerFactory.getLogger(MailService.class);
    static final int MAX_RECIPIENTS = 10;

    private final MailProperties properties;
    private final JavaMailSenderImpl sender;
    private final ThreadPoolExecutor background;

    public MailService(MailProperties properties) {
        this.properties = properties;
        if (!properties.enabled()) {
            this.sender = null;
            this.background = null;
            return;
        }
        if (properties.from() == null || properties.from().isBlank()) {
            throw new IllegalStateException("QAI_MAIL_FROM is required when QAI_MAIL_HOST is set");
        }
        JavaMailSenderImpl s = new JavaMailSenderImpl();
        s.setHost(properties.host().trim());
        s.setPort(properties.port());
        if (properties.username() != null && !properties.username().isBlank()) {
            s.setUsername(properties.username());
            s.setPassword(properties.password());
        }
        s.setDefaultEncoding("UTF-8");
        Properties js = s.getJavaMailProperties();
        String millis = Long.toString(properties.timeout().toMillis());
        String protocol = properties.ssl() ? "smtps" : "smtp";
        s.setProtocol(protocol);
        js.put("mail." + protocol + ".auth", Boolean.toString(s.getUsername() != null));
        js.put("mail." + protocol + ".connectiontimeout", millis);
        js.put("mail." + protocol + ".timeout", millis);
        js.put("mail." + protocol + ".writetimeout", millis);
        if (!properties.ssl()) {
            js.put("mail.smtp.starttls.enable", Boolean.toString(properties.startTls()));
            js.put("mail.smtp.starttls.required", Boolean.toString(properties.startTls()));
        }
        this.sender = s;
        this.background = new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(100),
            r -> {
                Thread t = new Thread(r, "qai-account-mail");
                t.setDaemon(true);
                return t;
            },
            (r, executor) -> log.warn("Account e-mail dropped: the mail queue is full")
        );
    }

    public boolean available() {
        return sender != null;
    }

    /**
     * Validates notification recipients: 1-10 syntactically valid addresses, each in an allowed domain when an
     * allowlist is configured. Returns them trimmed, lower-cased and de-duplicated.
     */
    public List<String> recipients(List<String> raw) {
        if (raw == null || raw.isEmpty() || raw.size() > MAX_RECIPIENTS) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "recipients: 1-" + MAX_RECIPIENTS + " e-mail addresses"
        );
        Set<String> out = new LinkedHashSet<>();
        for (String r : raw) {
            String address = r == null ? "" : r.trim().toLowerCase(Locale.ROOT);
            if (address.length() > 254 || !valid(address)) throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "recipients: '" + (address.length() > 60 ? address.substring(0, 60) + "..." : address) + "' is not a valid e-mail address"
            );
            String domain = address.substring(address.lastIndexOf('@') + 1);
            if (
                !properties.allowedDomains().isEmpty() &&
                properties.allowedDomains().stream().noneMatch(d -> domain.equals(d) || domain.endsWith("." + d))
            ) throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "recipients: domain " + domain + " is not allowed on this server"
            );
            out.add(address);
        }
        return new ArrayList<>(out);
    }

    private static boolean valid(String address) {
        if (address.isEmpty() || address.indexOf('@') < 1 || address.contains(",")) return false;
        try {
            InternetAddress parsed = new InternetAddress(address, true);
            parsed.validate();
            return address.equals(parsed.getAddress()) && parsed.getPersonal() == null;
        } catch (AddressException e) {
            return false;
        }
    }

    /** Sends now (caller handles retries). Line breaks are removed from the subject. */
    public void send(List<String> to, String subject, String text) throws MailException {
        if (sender == null) throw new QaiException(
            ErrorCode.SERVICE_UNAVAILABLE,
            "E-mail is not configured on this server"
        );
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(properties.from().trim());
        message.setTo(to.toArray(String[]::new));
        message.setSubject(subject.replaceAll("[\\r\\n]+", " ").trim());
        message.setText(text);
        sender.send(message);
    }

    /** Sends one account e-mail after the current transaction commits (immediately without a transaction). */
    public void sendAfterCommit(String to, String subject, String text) {
        if (background == null) return;
        Runnable task = () -> {
            try {
                send(List.of(to), subject, text);
            } catch (MailException | QaiException e) {
                // The recipient is not logged (personal data); the user can request another link.
                log.warn("Account e-mail could not be sent: {}", e.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        background.execute(task);
                    }
                }
            );
        } else {
            background.execute(task);
        }
    }

    @PreDestroy
    void shutdown() {
        if (background != null) background.shutdown();
    }
}
