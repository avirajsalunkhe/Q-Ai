package com.qai.notifications;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.SecureTokens;
import com.qai.credentials.SecretSealer;
import com.qai.environments.NetworkPolicyService;
import com.qai.events.EventQueryService;
import com.qai.events.ProjectEvent;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mail.MailException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Turns notable project events into in-app notifications and webhook deliveries, then delivers them. Ingestion
 * follows a per-project cursor over the event log (MySQL is authoritative), so a restart neither loses nor repeats
 * notifications; a delivery is unique per target and event. Deliveries are claimed with FOR UPDATE SKIP LOCKED, sent
 * outside any transaction with a bounded timeout and no redirects, retried with exponential backoff and dead-lettered
 * after the last attempt (a person can replay them).
 */
@Service
public class NotificationDispatcher {

    private static final Logger log = LoggerFactory.getLogger(
        NotificationDispatcher.class
    );
    static final Duration LEASE = Duration.ofMinutes(2);
    static final Duration FIRST_BACKOFF = Duration.ofSeconds(30);
    static final Duration MAX_BACKOFF = Duration.ofHours(1);
    static final int BATCH = 200;

    private final NamedParameterJdbcTemplate jdbc;
    private final NotificationService notifications;
    private final EventQueryService events;
    private final NetworkPolicyService network;
    private final SecretSealer sealer;
    private final MailService mail;
    private final ObjectMapper json;
    private final String publicBaseUrl;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final HttpClient http;

    public NotificationDispatcher(
        NamedParameterJdbcTemplate jdbc,
        NotificationService notifications,
        EventQueryService events,
        NetworkPolicyService network,
        SecretSealer sealer,
        MailService mail,
        ObjectMapper json,
        @Value("${qai.users.public-base-url}") String publicBaseUrl,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.events = events;
        this.network = network;
        this.sealer = sealer;
        this.mail = mail;
        this.json = json;
        this.publicBaseUrl = publicBaseUrl.replaceAll("/+$", "");
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    }

    // --- CI callbacks ----------------------------------------------------------------------------------------------

    /**
     * Records a CI callback for a run started with a CI token. The URL must pass the project's network policy; the
     * callback is signed with HMAC-SHA256 keyed by the SHA-256 (hex) of the CI token, which the pipeline can compute.
     */
    /** Validates a CI callback URL (http(s), length, project network policy); returns it trimmed. */
    public String checkCallbackUrl(UUID projectId, String url) {
        String target = url == null ? "" : url.trim();
        if (
            target.isEmpty() ||
            target.length() > 2048 ||
            !(target.startsWith("https://") || target.startsWith("http://"))
        ) {
            throw new QaiException(
                com.qai.common.error.ErrorCode.VALIDATION_FAILED,
                "X-Qai-Callback-Url must be an http(s) URL of at most 2048 characters"
            );
        }
        network.validate(projectId, target);
        return target;
    }

    public void registerCiCallback(
        UUID projectId,
        UUID runId,
        UUID tokenId,
        String token,
        String url
    ) {
        String target = checkCallbackUrl(projectId, url);
        SecretSealer.Sealed sealed = sealer.seal(
            SecureTokens.sha256Hex(token),
            callbackAad(projectId, runId)
        );
        jdbc.update(
            "INSERT IGNORE INTO ci_callbacks (run_id, project_id, token_id, url, secret_ciphertext, secret_wrapped_key, secret_key_id, " +
                "created_at) VALUES (:run, :p, :token, :url, :ct, :wk, :kid, :now)",
            NotificationService.p(projectId)
                .addValue("run", runId.toString())
                .addValue("token", tokenId.toString())
                .addValue("url", target)
                .addValue("ct", sealed.ciphertext())
                .addValue("wk", sealed.wrappedKey())
                .addValue("kid", sealed.keyId())
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    // --- ingestion -------------------------------------------------------------------------------------------------

    /** Ingests new events of every active project; returns how many events produced notifications. */
    public int ingest() {
        List<String> projects = jdbc.queryForList(
            "SELECT id FROM projects WHERE status = 'ACTIVE'",
            new MapSqlParameterSource(),
            String.class
        );
        int n = 0;
        for (String p : projects) {
            try {
                n += ingest(UUID.fromString(p));
            } catch (RuntimeException e) {
                log.warn(
                    "Notification ingestion for project {} failed: {}",
                    p,
                    e.getMessage()
                );
            }
        }
        return n;
    }

    /**
     * One batch for one project. A project without a cursor starts at its latest event (history is not replayed as
     * notifications). Notifications, deliveries and the cursor commit together.
     */
    public int ingest(UUID projectId) {
        Integer done = tx.execute(s -> {
            List<Long> cursor = jdbc.queryForList(
                "SELECT last_sequence FROM notification_cursors WHERE project_id = :p FOR UPDATE",
                NotificationService.p(projectId),
                Long.class
            );
            Instant now = clock.instant();
            if (cursor.isEmpty()) {
                jdbc.update(
                    "INSERT IGNORE INTO notification_cursors (project_id, last_sequence, updated_at) VALUES (:p, :seq, :now)",
                    NotificationService.p(projectId)
                        .addValue("seq", events.systemLatestSequence(projectId))
                        .addValue("now", Timestamp.from(now))
                );
                return 0;
            }
            List<ProjectEvent> batch = events.systemAfter(
                projectId,
                cursor.get(0),
                BATCH
            );
            if (batch.isEmpty()) return 0;
            List<Map<String, Object>> channels = jdbc.queryForList(
                "SELECT id, url, CAST(topics AS CHAR) topics FROM notification_channels WHERE project_id = :p AND enabled = TRUE",
                NotificationService.p(projectId)
            );
            int matched = 0;
            for (ProjectEvent e : batch) {
                NotificationTopics.Match match = NotificationTopics.match(
                    new NotificationTopics.Event(
                        e.eventType(),
                        e.severity().name(),
                        e.message(),
                        e.metadata()
                    )
                );
                if (match != null) {
                    matched++;
                    record(projectId, e, match, channels, now);
                }
                if (
                    "execution.finished".equals(e.eventType()) &&
                    e.runId() != null
                ) callback(projectId, e, now);
            }
            jdbc.update(
                "UPDATE notification_cursors SET last_sequence = :seq, updated_at = :now WHERE project_id = :p",
                NotificationService.p(projectId)
                    .addValue(
                        "seq",
                        batch.get(batch.size() - 1).sequenceNumber()
                    )
                    .addValue("now", Timestamp.from(now))
            );
            return matched;
        });
        return done == null ? 0 : done;
    }

    private void record(
        UUID projectId,
        ProjectEvent e,
        NotificationTopics.Match match,
        List<Map<String, Object>> channels,
        Instant now
    ) {
        String primary = match.topics().get(0);
        jdbc.update(
            "INSERT IGNORE INTO project_notifications (id, project_id, event_id, sequence_number, topic, severity, title, body, link, created_at) " +
                "VALUES (:id, :p, :event, :seq, :topic, :severity, :title, :body, :link, :now)",
            NotificationService.p(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("event", e.eventId().toString())
                .addValue("seq", e.sequenceNumber())
                .addValue("topic", primary)
                .addValue("severity", e.severity().name())
                .addValue("title", match.title())
                .addValue("body", e.message() == null ? "" : e.message().length() > 2000 ? e.message().substring(0, 2000) : e.message())
                .addValue("link", link(e))
                .addValue("now", Timestamp.from(now))
        );
        for (Map<String, Object> c : channels) {
            String topics = String.valueOf(c.get("topics"));
            String hit = null;
            for (String t : match.topics())
                if (topics.contains("\"" + t + "\"")) {
                    hit = t;
                    break;
                }
            if (hit == null) continue;
            String channelId = String.valueOf(c.get("id"));
            jdbc.update(
                "INSERT IGNORE INTO notification_deliveries (id, project_id, channel_id, target_key, event_id, topic, url, payload, state, " +
                    "next_attempt_at, created_at) VALUES (:id, :p, :c, :target, :event, :topic, :url, CAST(:payload AS JSON), 'PENDING', :now, :now)",
                NotificationService.p(projectId)
                    .addValue("id", Ids.newId().toString())
                    .addValue("c", channelId)
                    .addValue("target", "channel:" + channelId)
                    .addValue("event", e.eventId().toString())
                    .addValue("topic", hit)
                    .addValue("url", String.valueOf(c.get("url")))
                    .addValue(
                        "payload",
                        notifications.write(
                            payload(projectId, e, match.topics(), match.title())
                        )
                    )
                    .addValue("now", Timestamp.from(now))
            );
        }
    }

    private void callback(UUID projectId, ProjectEvent e, Instant now) {
        List<String> url = jdbc.queryForList(
            "SELECT url FROM ci_callbacks WHERE project_id = :p AND run_id = :run AND queued_at IS NULL",
            NotificationService.p(projectId).addValue(
                "run",
                e.runId().toString()
            ),
            String.class
        );
        if (url.isEmpty()) return;
        jdbc.update(
            "INSERT IGNORE INTO notification_deliveries (id, project_id, callback_run_id, target_key, event_id, topic, url, payload, state, " +
                "next_attempt_at, created_at) VALUES (:id, :p, :run, :target, :event, 'CI_CALLBACK', :url, CAST(:payload AS JSON), 'PENDING', :now, :now)",
            NotificationService.p(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("run", e.runId().toString())
                .addValue("target", "callback:" + e.runId())
                .addValue("event", e.eventId().toString())
                .addValue("url", url.get(0))
                .addValue(
                    "payload",
                    notifications.write(
                        payload(
                            projectId,
                            e,
                            List.of("CI_CALLBACK"),
                            "Test run finished"
                        )
                    )
                )
                .addValue("now", Timestamp.from(now))
        );
        jdbc.update(
            "UPDATE ci_callbacks SET queued_at = :now WHERE run_id = :run",
            new MapSqlParameterSource("run", e.runId().toString()).addValue(
                "now",
                Timestamp.from(now)
            )
        );
    }

    static Map<String, Object> payload(
        UUID projectId,
        ProjectEvent e,
        List<String> topics,
        String title
    ) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("id", e.eventId().toString());
        event.put("type", e.eventType());
        event.put("sequence", e.sequenceNumber());
        event.put("occurredAt", e.timestamp().toString());
        event.put("severity", e.severity().name());
        event.put("message", e.message());
        if (e.jobId() != null) event.put("jobId", e.jobId().toString());
        if (e.runId() != null) event.put("runId", e.runId().toString());
        event.put("metadata", e.metadata() == null ? Map.of() : e.metadata());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("topic", topics.get(0));
        out.put("topics", topics);
        out.put("title", title);
        out.put("project", Map.of("id", projectId.toString()));
        out.put("event", event);
        return out;
    }

    private static String link(ProjectEvent e) {
        return switch (e.eventType()) {
            case "execution.finished" -> e.runId() == null
                ? "/execution"
                : "/execution?run=" + e.runId();
            case "generation.finished" -> "/test-cases/generation";
            case
                "maintenance.changes_detected",
                "repository.reconciled" -> "/maintenance";
            default -> "/logs";
        };
    }

    // --- delivery --------------------------------------------------------------------------------------------------

    private record Claimed(
        UUID id,
        UUID projectId,
        UUID channelId,
        UUID callbackRunId,
        UUID eventId,
        String topic,
        String url,
        String payload,
        int attempts,
        int maxAttempts
    ) {}

    /** Sends due deliveries; returns how many were delivered. */
    public int deliver() {
        Instant now = clock.instant();
        List<Claimed> claimed = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, project_id, channel_id, callback_run_id, event_id, topic, url, CAST(payload AS CHAR) payload, attempts, max_attempts " +
                    "FROM notification_deliveries WHERE state IN ('PENDING', 'RETRYING') AND next_attempt_at <= :now " +
                    "ORDER BY next_attempt_at LIMIT 20 FOR UPDATE SKIP LOCKED",
                new MapSqlParameterSource("now", Timestamp.from(now))
            );
            List<Claimed> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                // The lease: another instance retries only after it expires (a crash mid-send re-sends once).
                jdbc.update(
                    "UPDATE notification_deliveries SET state = 'RETRYING', attempts = attempts + 1, next_attempt_at = :lease WHERE id = :id",
                    new MapSqlParameterSource("id", r.get("id")).addValue(
                        "lease",
                        Timestamp.from(now.plus(LEASE))
                    )
                );
                out.add(
                    new Claimed(
                        UUID.fromString(String.valueOf(r.get("id"))),
                        UUID.fromString(String.valueOf(r.get("project_id"))),
                        r.get("channel_id") == null
                            ? null
                            : UUID.fromString(
                                  String.valueOf(r.get("channel_id"))
                              ),
                        r.get("callback_run_id") == null
                            ? null
                            : UUID.fromString(
                                  String.valueOf(r.get("callback_run_id"))
                              ),
                        UUID.fromString(String.valueOf(r.get("event_id"))),
                        String.valueOf(r.get("topic")),
                        String.valueOf(r.get("url")),
                        String.valueOf(r.get("payload")),
                        ((Number) r.get("attempts")).intValue() + 1,
                        ((Number) r.get("max_attempts")).intValue()
                    )
                );
            }
            return out;
        });
        int delivered = 0;
        for (Claimed c : claimed == null ? List.<Claimed>of() : claimed) {
            if (send(c)) delivered++;
        }
        return delivered;
    }

    private boolean send(Claimed c) {
        if (c.url().startsWith(NotificationService.MAILTO)) return sendMail(c);
        Integer status = null;
        String error;
        try {
            String secret = secret(c);
            URI uri = network.validate(c.projectId(), c.url()); // DNS can change after the channel was saved
            long ts = clock.instant().getEpochSecond();
            byte[] body = c.payload().getBytes(StandardCharsets.UTF_8);
            HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("User-Agent", "Q-AI-Notifications/1")
                .header("X-Qai-Delivery", c.id().toString())
                .header("X-Qai-Event", c.eventId().toString())
                .header("X-Qai-Topic", c.topic())
                .header("X-Qai-Timestamp", Long.toString(ts))
                .header("X-Qai-Signature", "sha256=" + sign(secret, ts, body))
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
            HttpResponse<Void> response = http.send(
                request,
                HttpResponse.BodyHandlers.discarding()
            );
            status = response.statusCode();
            if (status >= 200 && status < 300) {
                settle(c, "DELIVERED", status, null);
                return true;
            }
            error = "HTTP " + status;
        } catch (QaiException e) {
            error = e.getMessage();
        } catch (IOException e) {
            error =
                e.getClass().getSimpleName() +
                (e.getMessage() == null ? "" : ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "Interrupted";
        }
        boolean permanent =
            status != null &&
            (status == 410 ||
                (status >= 400 &&
                    status < 500 &&
                    status != 408 &&
                    status != 429));
        settle(
            c,
            permanent || c.attempts() >= c.maxAttempts() ? "DEAD" : "RETRYING",
            status,
            error
        );
        return false;
    }

    /** E-mail channel: plain text to the channel's recipients; SMTP failures are retried like HTTP failures. */
    private boolean sendMail(Claimed c) {
        String error;
        try {
            JsonNode payload = json.readTree(c.payload());
            String title = payload.path("title").asText("TEST".equals(c.topic()) ? "Test notification" : c.topic());
            mail.send(
                NotificationService.recipients(c.url()),
                "[Q-AI] " + title,
                mailText(payload, title, publicBaseUrl)
            );
            settle(c, "DELIVERED", null, null);
            return true;
        } catch (MailException | QaiException e) {
            error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        } catch (JsonProcessingException e) {
            error = "Corrupt payload";
        }
        settle(c, c.attempts() >= c.maxAttempts() ? "DEAD" : "RETRYING", null, error);
        return false;
    }

    static String mailText(JsonNode payload, String title, String baseUrl) {
        JsonNode event = payload.path("event");
        StringBuilder text = new StringBuilder(title).append("\n\n");
        String message = event.path("message").asText("");
        if (!message.isBlank()) text.append(message).append("\n\n");
        text.append("Topic: ").append(payload.path("topic").asText()).append("\n");
        if (event.hasNonNull("type")) text
            .append("Event: ")
            .append(event.path("type").asText())
            .append(" at ")
            .append(event.path("occurredAt").asText())
            .append("\n");
        text.append("Project: ").append(payload.path("project").path("id").asText()).append("\n");
        if (event.hasNonNull("runId")) text.append("Run: ").append(event.path("runId").asText()).append("\n");
        text
            .append("\nOpen Q-AI: ")
            .append(baseUrl)
            .append("/notifications\n\n")
            .append("You receive this because a Q-AI project administrator added this address to a notification channel.\n");
        return text.toString();
    }

    private void settle(Claimed c, String state, Integer status, String error) {
        Instant now = clock.instant();
        String clipped =
            error == null
                ? null
                : error.length() > 500
                  ? error.substring(0, 500)
                  : error;
        jdbc.update(
            "UPDATE notification_deliveries SET state = :state, last_status = :status, last_error = :error, next_attempt_at = :next, " +
                "delivered_at = :delivered WHERE id = :id",
            new MapSqlParameterSource("id", c.id().toString())
                .addValue("state", state)
                .addValue("status", status)
                .addValue("error", clipped)
                .addValue(
                    "next",
                    Timestamp.from(
                        "RETRYING".equals(state)
                            ? now.plus(backoff(c.attempts()))
                            : now
                    )
                )
                .addValue(
                    "delivered",
                    "DELIVERED".equals(state) ? Timestamp.from(now) : null
                )
        );
        if (c.channelId() != null) jdbc.update(
            "UPDATE notification_channels SET last_delivery_at = :now, last_error = :error WHERE id = :id",
            new MapSqlParameterSource("id", c.channelId().toString())
                .addValue("now", Timestamp.from(now))
                .addValue("error", "DELIVERED".equals(state) ? null : clipped)
        );
        if (!"DELIVERED".equals(state)) log.info(
            "Notification delivery {} {} (attempt {} of {}): {}",
            c.id(),
            state,
            c.attempts(),
            c.maxAttempts(),
            clipped
        );
    }

    /**
     * Retention: removes finished deliveries (DELIVERED or DEAD) and queued CI callbacks older than {@code deliveryDays},
     * and in-app notifications older than {@code notificationDays}; at most 1000 rows per table and call.
     */
    public int purge(int deliveryDays, int notificationDays) {
        Instant now = clock.instant();
        MapSqlParameterSource d = new MapSqlParameterSource(
            "before",
            Timestamp.from(now.minus(Duration.ofDays(Math.max(1, deliveryDays))))
        );
        MapSqlParameterSource n = new MapSqlParameterSource(
            "before",
            Timestamp.from(now.minus(Duration.ofDays(Math.max(1, notificationDays))))
        );
        int removed = jdbc.update(
            "DELETE FROM notification_deliveries WHERE state IN ('DELIVERED', 'DEAD') AND created_at < :before LIMIT 1000",
            d
        );
        removed += jdbc.update(
            "DELETE FROM ci_callbacks WHERE queued_at IS NOT NULL AND queued_at < :before LIMIT 1000",
            d
        );
        removed += jdbc.update(
            "DELETE FROM project_notifications WHERE created_at < :before LIMIT 1000",
            n
        );
        return removed;
    }

    /** 30 s, 1 min, 2 min, ... capped at 1 h. */
    static Duration backoff(int attempt) {
        long factor = 1L << Math.min(Math.max(attempt - 1, 0), 20);
        Duration d = FIRST_BACKOFF.multipliedBy(factor);
        return d.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : d;
    }

    private String secret(Claimed c) {
        String table =
            c.channelId() != null ? "notification_channels" : "ci_callbacks";
        String key = c.channelId() != null ? "id" : "run_id";
        String id =
            c.channelId() != null
                ? c.channelId().toString()
                : c.callbackRunId().toString();
        List<SecretSealer.Sealed> rows = jdbc.query(
            "SELECT secret_ciphertext, secret_wrapped_key, secret_key_id FROM " +
                table +
                " WHERE " +
                key +
                " = :id",
            new MapSqlParameterSource("id", id),
            (rs, i) ->
                new SecretSealer.Sealed(
                    rs.getBytes(1),
                    rs.getBytes(2),
                    rs.getString(3)
                )
        );
        if (rows.isEmpty()) throw new QaiException(
            com.qai.common.error.ErrorCode.NOT_FOUND,
            "The delivery's channel or callback no longer exists"
        );
        return sealer.open(
            rows.get(0),
            c.channelId() != null
                ? NotificationService.aad(c.projectId(), c.channelId())
                : callbackAad(c.projectId(), c.callbackRunId())
        );
    }

    static String callbackAad(UUID projectId, UUID runId) {
        return "ci_callback:" + projectId + ":" + runId;
    }

    /** HMAC-SHA256 over "{timestamp}.{body}" (hex); receivers recompute it and reject stale timestamps. */
    public static String sign(String secret, long timestamp, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(
                new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
                )
            );
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
