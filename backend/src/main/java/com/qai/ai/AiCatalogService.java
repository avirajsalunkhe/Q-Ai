package com.qai.ai;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Global AI provider and model catalogue (administrators only). Model identifiers and prices live here, never in
 * code. A provider is usable by the AI engine only when it is enabled AND an administrator approved sending project
 * data to it; every approval change is audited.
 */
@Service
public class AiCatalogService {

    public enum Adapter {
        ANTHROPIC,
        OPENAI,
        GEMINI,
    }

    public enum Tier {
        FAST,
        BALANCED,
        DEEP,
    }

    public static final String PROVIDER_KEY_REGEX =
        "^[a-z0-9][a-z0-9._-]{0,63}$";
    public static final String MODEL_ID_REGEX =
        "^[A-Za-z0-9][A-Za-z0-9._:/@-]{0,99}$";
    private static final Pattern PROVIDER_KEY = Pattern.compile(
        PROVIDER_KEY_REGEX
    );
    private static final Pattern MODEL_ID = Pattern.compile(MODEL_ID_REGEX);

    public record ModelView(
        UUID id,
        String providerKey,
        String modelId,
        Tier tier,
        BigDecimal inputUsdPerMtok,
        BigDecimal outputUsdPerMtok,
        BigDecimal cacheReadUsdPerMtok,
        BigDecimal cacheWriteUsdPerMtok,
        int maxOutputTokens,
        int contextWindowTokens,
        boolean enabled
    ) {}

    public record ProviderView(
        String providerKey,
        String displayName,
        Adapter adapter,
        boolean enabled,
        boolean dataSharingApproved,
        UUID approvedBy,
        Instant approvedAt,
        int maxConcurrency,
        int requestsPerMinute,
        int requestTimeoutMs,
        List<ModelView> models,
        Instant updatedAt
    ) {
        /** Enabled and approved for data sharing. */
        public boolean usable() {
            return enabled && dataSharingApproved;
        }
    }

    public record ProviderInput(
        @NotBlank @Size(max = 120) String displayName,
        @NotNull Adapter adapter,
        Boolean enabled,
        Boolean dataSharingApproved,
        @Min(1) @Max(64) Integer maxConcurrency,
        @Min(1) @Max(10000) Integer requestsPerMinute,
        @Min(1000) @Max(900000) Integer requestTimeoutMs
    ) {}

    public record ModelInput(
        @NotBlank
        @Size(max = 100)
        @jakarta.validation.constraints.Pattern(regexp = MODEL_ID_REGEX)
        String modelId,
        @NotNull Tier tier,
        @NotNull @DecimalMin("0") BigDecimal inputUsdPerMtok,
        @NotNull @DecimalMin("0") BigDecimal outputUsdPerMtok,
        @DecimalMin("0") BigDecimal cacheReadUsdPerMtok,
        @DecimalMin("0") BigDecimal cacheWriteUsdPerMtok,
        @Min(1) @Max(1000000) int maxOutputTokens,
        @Min(1) @Max(10000000) int contextWindowTokens,
        Boolean enabled
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final AuditService audit;
    private final Clock clock;

    public AiCatalogService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        AuditService audit,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.clock = clock;
    }

    // --- administration ----------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public List<ProviderView> list() {
        access.requireGlobal(Permission.AI_PROVIDER_MANAGE);
        return providers(false);
    }

    @Transactional
    public ProviderView upsertProvider(String providerKey, ProviderInput in) {
        QaiPrincipal principal = access.requireGlobal(
            Permission.AI_PROVIDER_MANAGE
        );
        requireKey(providerKey);
        Optional<ProviderView> existing = provider(providerKey);
        Timestamp now = Timestamp.from(clock.instant());
        boolean approved =
            in.dataSharingApproved() != null
                ? in.dataSharingApproved()
                : existing.map(ProviderView::dataSharingApproved).orElse(false);
        boolean approvalChanged =
            approved !=
            existing.map(ProviderView::dataSharingApproved).orElse(false);
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("k", providerKey)
            .addValue("name", in.displayName().trim())
            .addValue("adapter", in.adapter().name())
            .addValue(
                "enabled",
                in.enabled() != null
                    ? in.enabled()
                    : existing.map(ProviderView::enabled).orElse(false)
            )
            .addValue("approved", approved)
            .addValue(
                "conc",
                in.maxConcurrency() != null
                    ? in.maxConcurrency()
                    : existing.map(ProviderView::maxConcurrency).orElse(4)
            )
            .addValue(
                "rpm",
                in.requestsPerMinute() != null
                    ? in.requestsPerMinute()
                    : existing.map(ProviderView::requestsPerMinute).orElse(60)
            )
            .addValue(
                "timeout",
                in.requestTimeoutMs() != null
                    ? in.requestTimeoutMs()
                    : existing
                          .map(ProviderView::requestTimeoutMs)
                          .orElse(120000)
            )
            .addValue("now", now)
            .addValue(
                "by",
                approved
                    ? approvalChanged
                        ? principal.userId().toString()
                        : existing
                              .map(ProviderView::approvedBy)
                              .map(UUID::toString)
                              .orElse(principal.userId().toString())
                    : null
            )
            .addValue(
                "at",
                approved
                    ? approvalChanged
                        ? now
                        : existing
                              .map(ProviderView::approvedAt)
                              .map(Timestamp::from)
                              .orElse(now)
                    : null
            );
        if (existing.isEmpty()) {
            jdbc.update(
                "INSERT INTO ai_providers (provider_key, display_name, adapter, enabled, data_sharing_approved, " +
                    "approved_by, approved_at, max_concurrency, requests_per_minute, request_timeout_ms, created_at, updated_at) " +
                    "VALUES (:k, :name, :adapter, :enabled, :approved, :by, :at, :conc, :rpm, :timeout, :now, :now)",
                p
            );
        } else {
            jdbc.update(
                "UPDATE ai_providers SET display_name = :name, adapter = :adapter, enabled = :enabled, " +
                    "data_sharing_approved = :approved, approved_by = :by, approved_at = :at, max_concurrency = :conc, " +
                    "requests_per_minute = :rpm, request_timeout_ms = :timeout, updated_at = :now, version = version + 1 " +
                    "WHERE provider_key = :k",
                p
            );
        }
        Actor actor = Actor.user(principal.userId());
        audit.record(
            actor,
            existing.isEmpty() ? "ai.provider.create" : "ai.provider.update",
            "AI_PROVIDER",
            providerKey,
            null,
            Outcome.SUCCESS,
            Map.of(
                "adapter",
                in.adapter().name(),
                "enabled",
                p.getValue("enabled")
            )
        );
        if (approvalChanged) {
            audit.record(
                actor,
                approved
                    ? "ai.provider.data_sharing_approved"
                    : "ai.provider.data_sharing_revoked",
                "AI_PROVIDER",
                providerKey,
                null,
                Outcome.SUCCESS,
                Map.of()
            );
        }
        return provider(providerKey).orElseThrow();
    }

    @Transactional
    public ModelView addModel(String providerKey, ModelInput in) {
        QaiPrincipal principal = access.requireGlobal(
            Permission.AI_PROVIDER_MANAGE
        );
        requireKey(providerKey);
        if (provider(providerKey).isEmpty()) {
            throw QaiException.notFound("AI provider", providerKey);
        }
        requireModelId(in.modelId());
        Integer clash = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_models WHERE provider_key = :k AND model_id = :m",
            new MapSqlParameterSource()
                .addValue("k", providerKey)
                .addValue("m", in.modelId()),
            Integer.class
        );
        if (clash != null && clash > 0) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Model " + in.modelId() + " already exists for " + providerKey
            );
        }
        UUID id = Ids.newId();
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update(
            "INSERT INTO ai_models (id, provider_key, model_id, tier, input_usd_per_mtok, output_usd_per_mtok, " +
                "cache_read_usd_per_mtok, cache_write_usd_per_mtok, max_output_tokens, context_window_tokens, enabled, " +
                "created_at, updated_at) VALUES (:id, :k, :m, :tier, :in, :out, :cr, :cw, :maxOut, :ctx, :enabled, :now, :now)",
            modelParams(in)
                .addValue("id", id.toString())
                .addValue("k", providerKey)
                .addValue("now", now)
        );
        audit.record(
            Actor.user(principal.userId()),
            "ai.model.create",
            "AI_MODEL",
            id.toString(),
            null,
            Outcome.SUCCESS,
            Map.of("provider", providerKey, "model", in.modelId())
        );
        return model(id).orElseThrow();
    }

    @Transactional
    public ModelView updateModel(UUID id, ModelInput in) {
        QaiPrincipal principal = access.requireGlobal(
            Permission.AI_PROVIDER_MANAGE
        );
        ModelView current = model(id).orElseThrow(() ->
            QaiException.notFound("AI model", id)
        );
        requireModelId(in.modelId());
        int n = jdbc.update(
            "UPDATE ai_models SET model_id = :m, tier = :tier, input_usd_per_mtok = :in, output_usd_per_mtok = :out, " +
                "cache_read_usd_per_mtok = :cr, cache_write_usd_per_mtok = :cw, max_output_tokens = :maxOut, " +
                "context_window_tokens = :ctx, enabled = :enabled, updated_at = :now, version = version + 1 WHERE id = :id",
            modelParams(in)
                .addValue("id", id.toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        if (n == 0) {
            throw QaiException.notFound("AI model", id);
        }
        audit.record(
            Actor.user(principal.userId()),
            "ai.model.update",
            "AI_MODEL",
            id.toString(),
            null,
            Outcome.SUCCESS,
            Map.of("provider", current.providerKey(), "model", in.modelId())
        );
        return model(id).orElseThrow();
    }

    @Transactional
    public void deleteModel(UUID id) {
        QaiPrincipal principal = access.requireGlobal(
            Permission.AI_PROVIDER_MANAGE
        );
        ModelView current = model(id).orElseThrow(() ->
            QaiException.notFound("AI model", id)
        );
        jdbc.update(
            "DELETE FROM ai_models WHERE id = :id",
            new MapSqlParameterSource("id", id.toString())
        );
        audit.record(
            Actor.user(principal.userId()),
            "ai.model.delete",
            "AI_MODEL",
            id.toString(),
            null,
            Outcome.SUCCESS,
            Map.of(
                "provider",
                current.providerKey(),
                "model",
                current.modelId()
            )
        );
    }

    // --- read access without a user (AI engine, budgets) ---------------------------------------------------------

    /** Providers that are enabled and approved for data sharing, each with its enabled models. */
    @Transactional(readOnly = true)
    public List<ProviderView> usableProviders() {
        return providers(true);
    }

    /** Names of every catalogued provider (any state), for policy validation. */
    @Transactional(readOnly = true)
    public List<String> providerKeys() {
        return jdbc.queryForList(
            "SELECT provider_key FROM ai_providers ORDER BY provider_key",
            new MapSqlParameterSource(),
            String.class
        );
    }

    @Transactional(readOnly = true)
    public Optional<ModelView> model(String providerKey, String modelId) {
        return jdbc
            .query(
                "SELECT * FROM ai_models WHERE provider_key = :k AND model_id = :m",
                new MapSqlParameterSource()
                    .addValue("k", providerKey)
                    .addValue("m", modelId),
                (rs, i) -> modelRow(rs)
            )
            .stream()
            .findFirst();
    }

    /**
     * Estimated cost in micro-USD. Prices are USD per million tokens, so micro-USD = price x tokens. Rounded up so
     * that budgets are never under-charged.
     */
    public static long costMicros(
        ModelView m,
        long inputTokens,
        long outputTokens,
        long cacheReadTokens,
        long cacheWriteTokens
    ) {
        BigDecimal total = m
            .inputUsdPerMtok()
            .multiply(BigDecimal.valueOf(inputTokens))
            .add(
                m.outputUsdPerMtok().multiply(BigDecimal.valueOf(outputTokens))
            )
            .add(
                orElse(m.cacheReadUsdPerMtok(), m.inputUsdPerMtok()).multiply(
                    BigDecimal.valueOf(cacheReadTokens)
                )
            )
            .add(
                orElse(m.cacheWriteUsdPerMtok(), m.inputUsdPerMtok()).multiply(
                    BigDecimal.valueOf(cacheWriteTokens)
                )
            );
        return total.setScale(0, RoundingMode.CEILING).longValueExact();
    }

    // --- internals -----------------------------------------------------------------------------------------------

    private List<ProviderView> providers(boolean usableOnly) {
        Map<String, List<ModelView>> models = new LinkedHashMap<>();
        jdbc.query(
            "SELECT * FROM ai_models " +
                (usableOnly ? "WHERE enabled = TRUE " : "") +
                "ORDER BY provider_key, tier, model_id",
            new MapSqlParameterSource(),
            rs -> {
                ModelView m = modelRow(rs);
                models
                    .computeIfAbsent(m.providerKey(), k -> new ArrayList<>())
                    .add(m);
            }
        );
        return jdbc.query(
            "SELECT * FROM ai_providers " +
                (usableOnly
                    ? "WHERE enabled = TRUE AND data_sharing_approved = TRUE "
                    : "") +
                "ORDER BY provider_key",
            new MapSqlParameterSource(),
            (rs, i) ->
                providerRow(
                    rs,
                    models.getOrDefault(rs.getString("provider_key"), List.of())
                )
        );
    }

    private Optional<ProviderView> provider(String key) {
        return providers(false)
            .stream()
            .filter(p -> p.providerKey().equals(key))
            .findFirst();
    }

    private Optional<ModelView> model(UUID id) {
        return jdbc
            .query(
                "SELECT * FROM ai_models WHERE id = :id",
                new MapSqlParameterSource("id", id.toString()),
                (rs, i) -> modelRow(rs)
            )
            .stream()
            .findFirst();
    }

    private static MapSqlParameterSource modelParams(ModelInput in) {
        return new MapSqlParameterSource()
            .addValue("m", in.modelId())
            .addValue("tier", in.tier().name())
            .addValue("in", in.inputUsdPerMtok())
            .addValue("out", in.outputUsdPerMtok())
            .addValue("cr", in.cacheReadUsdPerMtok())
            .addValue("cw", in.cacheWriteUsdPerMtok())
            .addValue("maxOut", in.maxOutputTokens())
            .addValue("ctx", in.contextWindowTokens())
            .addValue("enabled", in.enabled() == null || in.enabled());
    }

    private static ProviderView providerRow(
        ResultSet rs,
        List<ModelView> models
    ) throws SQLException {
        String by = rs.getString("approved_by");
        Timestamp at = rs.getTimestamp("approved_at");
        return new ProviderView(
            rs.getString("provider_key"),
            rs.getString("display_name"),
            Adapter.valueOf(rs.getString("adapter")),
            rs.getBoolean("enabled"),
            rs.getBoolean("data_sharing_approved"),
            by == null ? null : UUID.fromString(by),
            at == null ? null : at.toInstant(),
            rs.getInt("max_concurrency"),
            rs.getInt("requests_per_minute"),
            rs.getInt("request_timeout_ms"),
            List.copyOf(models),
            rs.getTimestamp("updated_at").toInstant()
        );
    }

    private static ModelView modelRow(ResultSet rs) throws SQLException {
        return new ModelView(
            UUID.fromString(rs.getString("id")),
            rs.getString("provider_key"),
            rs.getString("model_id"),
            Tier.valueOf(rs.getString("tier")),
            rs.getBigDecimal("input_usd_per_mtok"),
            rs.getBigDecimal("output_usd_per_mtok"),
            rs.getBigDecimal("cache_read_usd_per_mtok"),
            rs.getBigDecimal("cache_write_usd_per_mtok"),
            rs.getInt("max_output_tokens"),
            rs.getInt("context_window_tokens"),
            rs.getBoolean("enabled")
        );
    }

    private static BigDecimal orElse(BigDecimal v, BigDecimal fallback) {
        return v == null ? fallback : v;
    }

    private static void requireKey(String key) {
        if (key == null || !PROVIDER_KEY.matcher(key).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Provider key must match " + PROVIDER_KEY_REGEX
            );
        }
    }

    private static void requireModelId(String id) {
        if (id == null || !MODEL_ID.matcher(id).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Model id must match " + MODEL_ID_REGEX
            );
        }
    }
}
