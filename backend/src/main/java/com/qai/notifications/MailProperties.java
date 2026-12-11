package com.qai.notifications;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Outgoing e-mail (SMTP). E-mail is off while {@code host} is blank.
 *
 * @param host SMTP host (env QAI_MAIL_HOST); blank disables e-mail
 * @param port SMTP port (QAI_MAIL_PORT, default 587)
 * @param username optional SMTP user (QAI_MAIL_USERNAME)
 * @param password optional SMTP password (QAI_MAIL_PASSWORD, a secret)
 * @param from sender address (QAI_MAIL_FROM), required when host is set
 * @param startTls require STARTTLS (QAI_MAIL_STARTTLS, default true)
 * @param ssl implicit TLS, e.g. port 465 (QAI_MAIL_SSL, default false)
 * @param allowedDomains optional recipient domain allowlist for notification channels (QAI_MAIL_ALLOWED_DOMAINS,
 *     comma separated); empty allows any domain
 * @param timeout connect, read and write timeout
 */
@ConfigurationProperties(prefix = "qai.mail")
public record MailProperties(
    String host,
    Integer port,
    String username,
    String password,
    String from,
    Boolean startTls,
    Boolean ssl,
    List<String> allowedDomains,
    Duration timeout
) {
    public MailProperties {
        port = port == null ? 587 : port;
        startTls = startTls == null || startTls;
        ssl = ssl != null && ssl;
        allowedDomains = allowedDomains == null
            ? List.of()
            : allowedDomains
                .stream()
                .map(d -> d.trim().toLowerCase(Locale.ROOT))
                .filter(d -> !d.isEmpty())
                .toList();
        timeout = timeout == null ? Duration.ofSeconds(10) : timeout;
    }

    public boolean enabled() {
        return host != null && !host.isBlank();
    }
}
