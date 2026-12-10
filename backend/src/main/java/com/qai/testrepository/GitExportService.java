package com.qai.testrepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.testrepository.PublicationService.Head;
import com.qai.testrepository.PublicationService.Plan;
import com.qai.testrepository.PublicationService.PlanFile;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Optional Git integration: mirrors each validated repository version into a local Git working repository per
 * project ({@code qai.maintenance.git-root}/{project}) as one commit on a dedicated, unprotected branch, ready for a
 * person to push and open a pull request. Q-AI never pushes, never commits to a protected branch, and refuses to
 * commit when the working repository holds changes or commits it did not make (manual work is never overwritten).
 * Rolling the Q-AI repository back to a validated version produces a new commit of that version.
 */
@Service
public class GitExportService {

    private static final Logger log = LoggerFactory.getLogger(
        GitExportService.class
    );
    static final List<String> DEFAULT_PROTECTED = List.of(
        "main",
        "master",
        "develop",
        "release/*"
    );
    private static final Pattern BRANCH = Pattern.compile(
        "^(?!/)(?!.*\\.\\.)(?!.*//)(?!.*\\.lock$)(?!.*/$)[A-Za-z0-9._/-]{1,200}$"
    );
    private static final Pattern EMAIL = Pattern.compile(
        "^[^\\s@<>]{1,100}@[^\\s@<>]{1,100}$"
    );
    private static final long TIMEOUT_SECONDS = 60;

    public record Settings(
        boolean enabled,
        String branch,
        List<String> protectedBranches,
        String authorName,
        String authorEmail,
        int lastPublication,
        String lastCommit,
        String lastError,
        boolean gitAvailable
    ) {}

    public record SettingsInput(
        Boolean enabled,
        String branch,
        List<String> protectedBranches,
        String authorName,
        String authorEmail
    ) {}

    public record Export(
        UUID id,
        int publicationNumber,
        String branch,
        String commit,
        String state,
        String message,
        Instant createdAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final PublicationService publications;
    private final StorageService storage;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final Path root;
    private final String git;

    public GitExportService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        PublicationService publications,
        StorageService storage,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock,
        @Value("${qai.maintenance.git-root:../workspace/git}") String root,
        @Value("${qai.maintenance.git-executable:git}") String git,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.publications = publications;
        this.storage = storage;
        this.events = events;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
        this.root = Path.of(root).toAbsolutePath().normalize();
        this.git = git;
    }

    // --- settings ---------------------------------------------------------------------------------------------

    public Settings settings(UUID projectId) {
        access.require(projectId, Permission.SCRIPT_READ);
        return load(projectId);
    }

    @Transactional
    public Settings update(UUID projectId, SettingsInput in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.PROJECT_UPDATE
        );
        Settings cur = load(projectId);
        List<String> protectedBranches =
            in.protectedBranches() == null
                ? cur.protectedBranches()
                : in.protectedBranches();
        if (protectedBranches.size() > 50) throw invalid(
            "protectedBranches: at most 50"
        );
        for (String b : protectedBranches)
            if (
                b == null || !b.matches("^[A-Za-z0-9._/*-]{1,200}$")
            ) throw invalid("protectedBranches: invalid pattern");
        String branch = in.branch() == null ? cur.branch() : in.branch().trim();
        if (
            !BRANCH.matcher(branch).matches() || branch.startsWith("-")
        ) throw invalid("branch: not a valid branch name");
        if (isProtected(branch, protectedBranches)) throw invalid(
            "branch: " +
                branch +
                " is protected; Q-AI commits only to an unprotected branch"
        );
        String name =
            in.authorName() == null ? cur.authorName() : in.authorName().trim();
        if (
            name.isEmpty() ||
            name.length() > 100 ||
            name.matches(".*[<>\\n\\r].*")
        ) throw invalid("authorName: invalid");
        String email =
            in.authorEmail() == null
                ? cur.authorEmail()
                : in.authorEmail().trim();
        if (!EMAIL.matcher(email).matches()) throw invalid(
            "authorEmail: invalid"
        );
        boolean enabled = in.enabled() == null ? cur.enabled() : in.enabled();
        boolean branchChanged = !branch.equals(cur.branch());
        jdbc.update(
            "INSERT INTO git_integrations (project_id, enabled, branch, protected_branches, author_name, author_email, updated_by, updated_at) " +
                "VALUES (:p, :enabled, :branch, CAST(:protected AS JSON), :name, :email, :by, :now) ON DUPLICATE KEY UPDATE " +
                "enabled = VALUES(enabled), branch = VALUES(branch), protected_branches = VALUES(protected_branches), " +
                "author_name = VALUES(author_name), author_email = VALUES(author_email), updated_by = VALUES(updated_by), " +
                "updated_at = VALUES(updated_at), version = version + 1" +
                (branchChanged ? ", last_publication = 0" : ""),
            p(projectId)
                .addValue("enabled", enabled)
                .addValue("branch", branch)
                .addValue("protected", write(protectedBranches))
                .addValue("name", name)
                .addValue("email", email)
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        audit.record(
            Actor.user(user.userId()),
            "git.settings_update",
            "git_integration",
            projectId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of("enabled", enabled, "branch", branch)
        );
        return load(projectId);
    }

    public List<Export> exports(UUID projectId, int limit) {
        access.require(projectId, Permission.SCRIPT_READ);
        return jdbc.query(
            "SELECT id, publication_number, branch, commit_sha, state, message, created_at FROM git_exports WHERE project_id = :p " +
                "ORDER BY created_at DESC LIMIT :limit",
            p(projectId).addValue("limit", Math.max(1, Math.min(limit, 100))),
            (rs, n) ->
                new Export(
                    UUID.fromString(rs.getString(1)),
                    rs.getInt(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    rs.getTimestamp(7).toInstant()
                )
        );
    }

    // --- export -----------------------------------------------------------------------------------------------

    public Export export(UUID projectId) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        return exportAs(projectId, Actor.user(user.userId()));
    }

    /** Projects whose Git export is enabled and behind the repository head (maintenance sweep). */
    public List<UUID> behind() {
        return jdbc
            .queryForList(
                "SELECT g.project_id FROM git_integrations g JOIN repository_heads h ON h.project_id = g.project_id " +
                    "WHERE g.enabled = TRUE AND h.publication_number > g.last_publication AND g.last_error IS NULL LIMIT 50",
                new MapSqlParameterSource(),
                String.class
            )
            .stream()
            .map(UUID::fromString)
            .toList();
    }

    /** Commits the head repository version (callers check access). Serialized per project by a row lock. */
    public synchronized Export exportAs(UUID projectId, Actor actor) {
        Settings s = load(projectId);
        if (!s.enabled()) throw new QaiException(
            ErrorCode.CONFLICT,
            "Git integration is not enabled for this project"
        );
        Head head = publications.head(projectId);
        if (head.number() == 0) return record(
            projectId,
            0,
            s.branch(),
            null,
            "NO_CHANGES",
            "Nothing is published yet",
            actor
        );
        if (head.number() == s.lastPublication()) return record(
            projectId,
            head.number(),
            s.branch(),
            s.lastCommit(),
            "NO_CHANGES",
            "Version " + head.number() + " is already committed",
            actor
        );
        Path repo = root.resolve(projectId.toString()).normalize();
        try {
            if (!s.gitAvailable()) throw new GitException(
                "git is not available on the backend host"
            );
            if (
                isProtected(s.branch(), s.protectedBranches())
            ) throw new Refused("branch " + s.branch() + " is protected");
            prepare(repo, s);
            Plan plan = publications
                .committedPlan(projectId, head.number())
                .orElseThrow(() ->
                    new GitException(
                        "version " + head.number() + " has no committed plan"
                    )
                );
            replaceTree(projectId, repo, plan, head);
            git(repo, "add", "-A");
            if (run(repo, List.of("diff", "--cached", "--quiet")).code() == 0) {
                updateState(projectId, head.number(), s.lastCommit(), null);
                return record(
                    projectId,
                    head.number(),
                    s.branch(),
                    s.lastCommit(),
                    "NO_CHANGES",
                    "The tree did not change",
                    actor
                );
            }
            String message = message(projectId, head.number(), plan);
            runWithInput(
                repo,
                List.of(
                    "-c",
                    "user.name=" + s.authorName(),
                    "-c",
                    "user.email=" + s.authorEmail(),
                    "-c",
                    "commit.gpgsign=false",
                    "commit",
                    "-q",
                    "-F",
                    "-"
                ),
                message
            );
            String sha = git(repo, "rev-parse", "HEAD").trim();
            updateState(projectId, head.number(), sha, null);
            return record(
                projectId,
                head.number(),
                s.branch(),
                sha,
                "COMMITTED",
                message,
                actor
            );
        } catch (Refused e) {
            updateState(
                projectId,
                s.lastPublication(),
                s.lastCommit(),
                "Refused: " + e.getMessage()
            );
            return record(
                projectId,
                head.number(),
                s.branch(),
                null,
                "REFUSED",
                e.getMessage(),
                actor
            );
        } catch (GitException e) {
            updateState(
                projectId,
                s.lastPublication(),
                s.lastCommit(),
                e.getMessage()
            );
            log.warn(
                "Git export of project {} failed: {}",
                projectId,
                e.getMessage()
            );
            return record(
                projectId,
                head.number(),
                s.branch(),
                null,
                "FAILED",
                e.getMessage(),
                actor
            );
        }
    }

    /** Clears a refusal or failure after a person resolved it, so the next export runs. */
    public Settings acknowledge(UUID projectId) {
        access.require(projectId, Permission.SCRIPT_EDIT);
        updateState(
            projectId,
            load(projectId).lastPublication(),
            load(projectId).lastCommit(),
            null
        );
        return load(projectId);
    }

    // --- internals ----------------------------------------------------------------------------------------------

    private void prepare(Path repo, Settings s) {
        try {
            Files.createDirectories(repo);
        } catch (IOException e) {
            throw new GitException(
                "cannot create the working repository folder"
            );
        }
        boolean fresh = !Files.isDirectory(
            repo.resolve(".git"),
            LinkOption.NOFOLLOW_LINKS
        );
        if (fresh) {
            git(repo, "init", "-q", "-b", s.branch());
            return;
        }
        String branch = git(repo, "symbolic-ref", "--short", "HEAD").trim();
        if (!branch.equals(s.branch())) throw new Refused(
            "the working repository is on branch " +
                branch +
                ", not " +
                s.branch()
        );
        if (!git(repo, "status", "--porcelain").isBlank()) throw new Refused(
            "the working repository has uncommitted changes; commit or discard them first"
        );
        Result head = run(repo, List.of("rev-parse", "--verify", "-q", "HEAD"));
        String current = head.code() == 0 ? head.out().trim() : null;
        if (
            current != null && !current.equals(s.lastCommit())
        ) throw new Refused(
            "the branch has commits Q-AI did not make (head " +
                current.substring(0, Math.min(12, current.length())) +
                ")"
        );
    }

    private void replaceTree(UUID projectId, Path repo, Plan plan, Head head) {
        for (String tracked : git(repo, "ls-files", "-z").split("\0")) {
            if (tracked.isBlank()) continue;
            Path f = safe(repo, tracked);
            try {
                Files.deleteIfExists(f);
            } catch (IOException e) {
                throw new GitException("cannot replace " + tracked);
            }
        }
        for (PlanFile f : plan.files()) {
            String content = publications
                .readBlob(projectId, f.sha256())
                .orElseThrow(() ->
                    new GitException(
                        "stored version of " + f.path() + " is missing"
                    )
                );
            writeFile(
                safe(repo, f.path()),
                content.getBytes(StandardCharsets.UTF_8)
            );
        }
        Optional<InputStream> manifest = storage.read(
            StorageLocation.of(
                projectId,
                StorageArea.REPOSITORIES,
                PublicationService.TREE + "/" + ScriptPaths.MANIFEST
            )
        );
        if (manifest.isPresent()) {
            try (InputStream in = manifest.get()) {
                byte[] bytes = in.readAllBytes();
                if (
                    PublicationService.sha256(bytes).equals(
                        head.manifestSha256()
                    )
                ) writeFile(safe(repo, ScriptPaths.MANIFEST), bytes);
            } catch (IOException e) {
                throw new GitException("cannot read the manifest");
            }
        }
    }

    private String message(UUID projectId, int number, Plan plan) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT kind, added, updated, removed, rollback_of FROM repository_publications WHERE project_id = :p AND publication_number = :n",
            p(projectId).addValue("n", number)
        );
        StringBuilder m = new StringBuilder();
        if (rows.isEmpty()) m.append("Q-AI test repository version ").append(
            number
        );
        else {
            Map<String, Object> r = rows.get(0);
            String kind = String.valueOf(r.get("kind")).toLowerCase(
                Locale.ROOT
            );
            m.append("Q-AI test repository version ")
                .append(number)
                .append(" (")
                .append(kind)
                .append(
                    r.get("rollback_of") == null
                        ? ""
                        : " of version " + r.get("rollback_of")
                )
                .append(")\n\n")
                .append(r.get("added"))
                .append(" added, ")
                .append(r.get("updated"))
                .append(" updated, ")
                .append(r.get("removed"))
                .append(" removed; ")
                .append(plan.files().size())
                .append(" files.\n");
        }
        List<String> changed = new ArrayList<>();
        for (PlanFile f : plan.files())
            if (f.changed()) changed.add(
                "- " + f.path() + " (v" + f.version() + ", " + f.source() + ")"
            );
        if (!changed.isEmpty()) {
            m.append("\nChanged files:\n");
            for (String c : changed.subList(0, Math.min(changed.size(), 100)))
                m.append(c).append('\n');
            if (changed.size() > 100) m.append("- … and ")
                .append(changed.size() - 100)
                .append(" more\n");
        }
        m.append(
            "\nValidated by the Q-AI pipeline before publication. Q-AI does not push; review and push this branch.\n"
        );
        return m.toString();
    }

    private Export record(
        UUID projectId,
        int number,
        String branch,
        String commit,
        String state,
        String message,
        Actor actor
    ) {
        // The export row, its audit entry and its event are written together.
        return tx.execute(status ->
            recordInTransaction(projectId, number, branch, commit, state, message, actor)
        );
    }

    private Export recordInTransaction(
        UUID projectId,
        int number,
        String branch,
        String commit,
        String state,
        String message,
        Actor actor
    ) {
        UUID id = Ids.newId();
        Instant now = clock.instant();
        String text =
            message.length() > 2000 ? message.substring(0, 2000) : message;
        jdbc.update(
            "INSERT INTO git_exports (id, project_id, publication_number, branch, commit_sha, state, message, created_at) VALUES " +
                "(:id, :p, :n, :branch, :sha, :state, :message, :now)",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("n", number)
                .addValue("branch", branch)
                .addValue("sha", commit)
                .addValue("state", state)
                .addValue("message", text)
                .addValue("now", Timestamp.from(now))
        );
        if (!"NO_CHANGES".equals(state)) {
            audit.record(
                actor,
                "git.export",
                "git_integration",
                projectId.toString(),
                projectId,
                "COMMITTED".equals(state)
                    ? AuditService.Outcome.SUCCESS
                    : AuditService.Outcome.FAILURE,
                Map.of("publication", number, "state", state, "branch", branch)
            );
            events.append(
                EventDraft.of(
                    "repository.git_" + state.toLowerCase(Locale.ROOT),
                    projectId,
                    EventStage.PUBLICATION,
                    "COMMITTED".equals(state)
                        ? EventSeverity.INFO
                        : EventSeverity.WARN,
                    "COMMITTED".equals(state)
                        ? "Repository version " +
                              number +
                              " committed to Git branch " +
                              branch
                        : "Git export of version " +
                              number +
                              " " +
                              state.toLowerCase(Locale.ROOT) +
                              ": " +
                              text
                ).withMetadata(
                    Map.of(
                        "publication",
                        number,
                        "branch",
                        branch,
                        "state",
                        state
                    )
                )
            );
        }
        return new Export(id, number, branch, commit, state, text, now);
    }

    private void updateState(
        UUID projectId,
        int publication,
        String commit,
        String error
    ) {
        jdbc.update(
            "UPDATE git_integrations SET last_publication = :n, last_commit = :sha, last_error = :error, version = version + 1 " +
                "WHERE project_id = :p",
            p(projectId)
                .addValue("n", publication)
                .addValue("sha", commit)
                .addValue(
                    "error",
                    error == null
                        ? null
                        : error.length() > 1000
                          ? error.substring(0, 1000)
                          : error
                )
        );
    }

    private Settings load(UUID projectId) {
        List<Settings> rows = jdbc.query(
            "SELECT enabled, branch, CAST(protected_branches AS CHAR) pb, author_name, author_email, last_publication, last_commit, " +
                "last_error FROM git_integrations WHERE project_id = :p",
            p(projectId),
            (rs, n) ->
                new Settings(
                    rs.getBoolean(1),
                    rs.getString(2),
                    read(rs.getString(3)),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getInt(6),
                    rs.getString(7),
                    rs.getString(8),
                    gitAvailable()
                )
        );
        return rows.isEmpty()
            ? new Settings(
                  false,
                  "qai/tests",
                  DEFAULT_PROTECTED,
                  "Q-AI",
                  "qai@localhost.invalid",
                  0,
                  null,
                  null,
                  gitAvailable()
              )
            : rows.get(0);
    }

    static boolean isProtected(String branch, List<String> patterns) {
        for (String pattern : patterns) {
            if (
                pattern.endsWith("*")
                    ? branch.startsWith(
                          pattern.substring(0, pattern.length() - 1)
                      )
                    : branch.equals(pattern)
            ) return true;
        }
        return false;
    }

    private Boolean available;

    private synchronized boolean gitAvailable() {
        if (available == null) {
            try {
                available =
                    run(
                        Path.of(System.getProperty("java.io.tmpdir")),
                        List.of("--version")
                    ).code() == 0;
            } catch (GitException e) {
                available = false;
            }
        }
        return available;
    }

    private static Path safe(Path repo, String relative) {
        Path p = repo.resolve(relative).normalize();
        if (
            !p.startsWith(repo) ||
            p.equals(repo) ||
            repo.relativize(p).startsWith(".git")
        ) throw new GitException("unsafe path " + relative);
        return p;
    }

    private static void writeFile(Path target, byte[] bytes) {
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, bytes);
        } catch (IOException e) {
            throw new GitException("cannot write " + target.getFileName());
        }
    }

    private record Result(int code, String out) {}

    private String git(Path dir, String... args) {
        Result r = run(dir, List.of(args));
        if (r.code() != 0) throw new GitException(
            "git " + args[0] + " failed: " + r.out().trim()
        );
        return r.out();
    }

    private Result run(Path dir, List<String> args) {
        return runWithInput(dir, args, null);
    }

    private Result runWithInput(Path dir, List<String> args, String input) {
        List<String> cmd = new ArrayList<>();
        cmd.add(git);
        // No hooks, no user/system configuration, no prompts: only what Q-AI asks for runs.
        cmd.addAll(
            List.of(
                "-c",
                "core.hooksPath=.qai-no-hooks",
                "-c",
                "core.autocrlf=false"
            )
        );
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd)
            .directory(dir.toFile())
            .redirectErrorStream(true);
        Map<String, String> env = pb.environment();
        env.keySet().removeIf(k ->
            k.toUpperCase(Locale.ROOT).startsWith("GIT_")
        );
        env.put("GIT_CONFIG_NOSYSTEM", "1");
        env.put("GIT_CONFIG_GLOBAL", root.resolve(".qai-gitconfig").toString());
        env.put("GIT_TERMINAL_PROMPT", "0");
        try {
            Process process = pb.start();
            try (OutputStream stdin = process.getOutputStream()) {
                if (input != null) stdin.write(
                    input.getBytes(StandardCharsets.UTF_8)
                );
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream stdout = process.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = stdout.read(buf)) >= 0)
                    if (out.size() < 1_000_000) out.write(buf, 0, n);
            }
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new GitException(
                    "git " + args.get(args.size() - 1) + " timed out"
                );
            }
            return new Result(
                process.exitValue(),
                out.toString(StandardCharsets.UTF_8)
            );
        } catch (IOException e) {
            throw new GitException("cannot run git: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitException("interrupted");
        }
    }

    private List<String> read(String value) {
        try {
            return json.readValue(value, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored Git settings are unreadable",
                e
            );
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Git settings are not serialisable",
                e
            );
        }
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }

    /** A Git command failed (recorded on the integration; the next export waits for an acknowledgement). */
    static class GitException extends RuntimeException {

        GitException(String message) {
            super(message);
        }
    }

    /** Committing would overwrite or bypass work Q-AI did not do. */
    static final class Refused extends GitException {

        Refused(String message) {
            super(message);
        }
    }
}
