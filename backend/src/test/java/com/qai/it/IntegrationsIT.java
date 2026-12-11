package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.analytics.internal.PlatformMetrics;
import com.qai.notifications.NotificationDispatcher;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Approved integrations against real systems: the Prometheus scrape endpoint (bearer token), e-mail notification
 * channels and account e-mails through a real SMTP server (Mailpit from compose profile "mail-dev", SMTP
 * localhost:1025, API localhost:8025). The e-mail tests are skipped when Mailpit is not running.
 */
@RequiresInfrastructure
// Spring Boot tests disable metric exporters by default; this test checks the real Prometheus endpoint.
@AutoConfigureObservability(tracing = false)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IntegrationsIT {

    private static final String METRICS_TOKEN = ItEnv.randomHex(24);
    private static final String MAILPIT_API = "http://localhost:8025";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.auth.login-attempts-per-ip-per-minute", () -> "1000");
        registry.add("qai.security.http.requests-per-minute", () -> "100000");
        registry.add("qai.notifications.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.notifications.retention-initial-delay", () -> "PT1H");
        registry.add("qai.schedules.tick-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.reconcile-initial-delay", () -> "PT1H");
        registry.add("qai.metrics.token", () -> METRICS_TOKEN);
        registry.add("qai.metrics.refresh-interval", () -> "PT1H");
        registry.add("qai.mail.host", () -> "localhost");
        registry.add("qai.mail.port", () -> "1025");
        registry.add("qai.mail.start-tls", () -> "false");
        registry.add("qai.mail.from", () -> "qai@qai.test");
        registry.add("qai.mail.allowed-domains", () -> "qai.test");
    }

    record Resp(int status, JsonNode body, String raw) {}

    @Autowired
    TestRestTemplate http;

    @Autowired
    ObjectMapper json;

    @Autowired
    NotificationDispatcher dispatcher;

    @Autowired
    PlatformMetrics metrics;

    private final HttpClient client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(3))
        .build();
    private String admin;

    @BeforeAll
    void setUp() {
        admin = login(ItEnv.ADMIN_EMAIL, ItEnv.ADMIN_PASSWORD);
    }

    @Test
    void prometheusEndpointNeedsTheMetricsToken() {
        assertThat(scrape(null).getStatusCode().value()).isEqualTo(401);
        assertThat(scrape("Bearer wrong").getStatusCode().value()).isEqualTo(
            401
        );
        assertThat(scrape(admin).getStatusCode().value())
            .as("a user's access token is not a metrics token")
            .isEqualTo(401);
        call(HttpMethod.GET, "/api/v1/projects", null); // records an HTTP server timing
        ResponseEntity<String> ok = scrape("Bearer " + METRICS_TOKEN);
        assertThat(ok.getStatusCode().value()).isEqualTo(200);
        assertThat(ok.getBody())
            .contains("jvm_memory_used_bytes")
            .contains("http_server_requests_seconds_bucket")
            .contains("hikaricp_connections_active")
            .contains("application=\"qai-backend\"");
    }

    @Test
    void emailChannelsDeliverThroughSmtp() throws Exception {
        assumeTrue(
            mailpitRunning(),
            "Mailpit not running (docker compose --profile mail-dev up -d mailpit)"
        );
        UUID project = createProject("mail");
        String base = "/api/v1/projects/" + project + "/notifications/channels";
        String ops = "ops-" + ItEnv.randomHex(4) + "@qai.test";

        // Validation: recipients, allowlist, kind rules.
        assertThat(
            call(
                HttpMethod.POST,
                base,
                channel("bad", List.of("not-an-address"))
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.POST,
                base,
                channel("evil", List.of("x@evil.example"))
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.POST,
                base,
                Map.of(
                    "name",
                    "u",
                    "kind",
                    "EMAIL",
                    "url",
                    "https://x.example",
                    "recipients",
                    List.of(ops),
                    "topics",
                    List.of("JOB_FAILED")
                )
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.POST,
                base,
                Map.of(
                    "name",
                    "w",
                    "url",
                    "https://x.example",
                    "recipients",
                    List.of(ops),
                    "topics",
                    List.of("JOB_FAILED")
                )
            ).status()
        ).isEqualTo(400);

        Resp created = call(
            HttpMethod.POST,
            base,
            channel(
                "Team mail",
                List.of(ops.toUpperCase(), "Dev@Sub.QAI.test", ops)
            )
        );
        assertThat(created.status()).as(created.raw()).isEqualTo(201);
        assertThat(created.body().has("signingSecret")).isFalse();
        assertThat(
            com.qai.contracts.ContractSchemas.validate(
                com.qai.contracts.ContractSchemas.schema("notification.schema.json", "NotificationChannelCreated"),
                created.body()
            )
        ).isEmpty();
        JsonNode c = created.body().path("channel");
        assertThat(c.path("kind").asText()).isEqualTo("EMAIL");
        assertThat(
            json.convertValue(c.path("recipients"), List.class)
        ).containsExactly(ops, "dev@sub.qai.test");
        String id = c.path("id").asText();
        assertThat(
            call(
                HttpMethod.POST,
                base + "/" + id + "/rotate-secret",
                Map.of()
            ).status()
        ).isEqualTo(400);
        assertThat(
            call(
                HttpMethod.PUT,
                base + "/" + id,
                Map.of("kind", "WEBHOOK")
            ).status()
        ).isEqualTo(400);

        // A queued delivery shows up in the outbox gauge before it is sent.
        assertThat(
            call(HttpMethod.POST, base + "/" + id + "/test", Map.of()).status()
        ).isEqualTo(202);
        metrics.refresh();
        assertThat(scrape("Bearer " + METRICS_TOKEN).getBody()).containsPattern(
            "qai_notifications_deliveries\\{[^}]*state=\"PENDING\""
        );

        dispatcher.deliver();
        JsonNode mail = awaitMessage(ops, "[Q-AI] Test notification");
        assertThat(text(mail))
            .contains("Topic: TEST")
            .contains("/notifications");
        JsonNode deliveries = call(
            HttpMethod.GET,
            "/api/v1/projects/" + project + "/notifications/deliveries",
            null
        ).body();
        assertThat(deliveries.toString()).contains("\"state\":\"DELIVERED\"");
    }

    @Test
    void accountEmailsCarryWorkingLinks() throws Exception {
        assumeTrue(
            mailpitRunning(),
            "Mailpit not running (docker compose --profile mail-dev up -d mailpit)"
        );
        String email = "new-" + ItEnv.randomHex(4) + "@qai.test";
        Resp user = call(
            HttpMethod.POST,
            "/api/v1/users",
            Map.of("email", email, "displayName", "New User")
        );
        assertThat(user.status()).as(user.raw()).isEqualTo(201);

        String activation = token(
            text(awaitMessage(email, "Activate your Q-AI account"))
        );
        assertThat(
            user.body().path("activationLink").path("url").asText()
        ).endsWith("#token=" + activation);
        String password = "Pw-" + ItEnv.randomHex(12);
        assertThat(
            post(
                "/api/v1/auth/activate",
                Map.of("token", activation, "password", password)
            )
        ).isEqualTo(204);

        // Self-service reset: 202 for everyone, an e-mail only for the active account.
        assertThat(
            post(
                "/api/v1/auth/password-reset/request",
                Map.of("email", "nobody-" + ItEnv.randomHex(4) + "@qai.test")
            )
        ).isEqualTo(202);
        assertThat(
            post("/api/v1/auth/password-reset/request", Map.of("email", email))
        ).isEqualTo(202);
        String reset = token(
            text(awaitMessage(email, "Reset your Q-AI password"))
        );
        String newPassword = "Pw-" + ItEnv.randomHex(12);
        assertThat(
            post(
                "/api/v1/auth/password-reset/confirm",
                Map.of("token", reset, "newPassword", newPassword)
            )
        ).isEqualTo(204);
        assertThat(login(email, newPassword)).isNotBlank();
    }

    // --- helpers ---------------------------------------------------------------------------------------------

    private static Map<String, Object> channel(
        String name,
        List<String> recipients
    ) {
        return Map.of(
            "name",
            name,
            "kind",
            "EMAIL",
            "recipients",
            recipients,
            "topics",
            List.of("TESTS_FAILED")
        );
    }

    private static String token(String body) {
        int i = body.indexOf("#token=");
        assertThat(i).as(body).isPositive();
        return body.substring(i + 7).split("\\s")[0];
    }

    private boolean mailpitRunning() {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("localhost", 1025), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Polls Mailpit (account e-mails are sent asynchronously after commit). */
    private JsonNode awaitMessage(String to, String subject) throws Exception {
        String query = URLEncoder.encode(
            "to:" + to + " subject:\"" + subject + "\"",
            StandardCharsets.UTF_8
        );
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            JsonNode found = mailpit("/api/v1/search?query=" + query).path(
                "messages"
            );
            for (JsonNode m : found) {
                if (subject.equals(m.path("Subject").asText())) return mailpit(
                    "/api/v1/message/" + m.path("ID").asText()
                );
            }
            Thread.sleep(250);
        }
        throw new AssertionError(
            "No e-mail '" + subject + "' to " + to + " within 20 s"
        );
    }

    private static String text(JsonNode message) {
        return message.path("Text").asText();
    }

    private JsonNode mailpit(String path) throws Exception {
        HttpResponse<String> r = client.send(
            HttpRequest.newBuilder(URI.create(MAILPIT_API + path))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofString()
        );
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json.readTree(r.body());
    }

    private ResponseEntity<String> scrape(String authorization) {
        HttpHeaders h = new HttpHeaders();
        if (authorization != null) h.set(
            HttpHeaders.AUTHORIZATION,
            authorization.startsWith("Bearer ")
                ? authorization
                : "Bearer " + authorization
        );
        return http.exchange(
            "/actuator/prometheus",
            HttpMethod.GET,
            new HttpEntity<>(h),
            String.class
        );
    }

    private UUID createProject(String label) {
        String key = label + "-" + ItEnv.randomHex(4);
        Resp r = call(
            HttpMethod.POST,
            "/api/v1/projects",
            Map.of("key", key, "name", key)
        );
        assertThat(r.status()).as(r.raw()).isEqualTo(201);
        return UUID.fromString(r.body().path("id").asText());
    }

    private int post(String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return http
            .exchange(
                path,
                HttpMethod.POST,
                new HttpEntity<>(body, h),
                String.class
            )
            .getStatusCode()
            .value();
    }

    private String login(String email, String password) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> r = http.exchange(
            "/api/v1/auth/login",
            HttpMethod.POST,
            new HttpEntity<>(Map.of("email", email, "password", password), h),
            String.class
        );
        assertThat(r.getStatusCode().value()).as(r.getBody()).isEqualTo(200);
        return parse(r.getBody()).path("accessToken").asText();
    }

    private Resp call(HttpMethod method, String path, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(admin);
        ResponseEntity<String> r = http.exchange(
            path,
            method,
            new HttpEntity<>(body, h),
            String.class
        );
        return new Resp(
            r.getStatusCode().value(),
            parse(r.getBody()),
            r.getBody() == null ? "" : r.getBody()
        );
    }

    private JsonNode parse(String body) {
        try {
            return body == null || body.isBlank()
                ? json.createObjectNode()
                : json.readTree(body);
        } catch (IOException e) {
            throw new IllegalStateException("Not JSON: " + body, e);
        }
    }
}
