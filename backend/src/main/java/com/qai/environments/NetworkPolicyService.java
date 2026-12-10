package com.qai.environments;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.net.Cidr;
import com.qai.common.net.UrlPolicy;
import com.qai.environments.domain.NetworkAllowlistEntity;
import com.qai.environments.domain.NetworkAllowlistRepository;
import com.qai.projects.ProjectService;
import java.net.InetAddress;
import java.net.URI;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Outbound destination policy (SSRF protection): project allowed domains + the global administrator-approved
 * allowlist for private networks. Used when environments and auth profiles are saved, and by workers through the
 * internal URL-check endpoint before navigating or following redirects.
 */
@Service
public class NetworkPolicyService {

    public record AllowlistEntry(
        UUID id,
        String kind,
        String value,
        String description,
        UUID approvedBy,
        java.time.Instant createdAt
    ) {}

    private static final int MAX_ENTRIES = 500;

    private final NetworkAllowlistRepository allowlist;
    private final ProjectService projects;
    private final AuditService audit;
    private final UrlPolicy urlPolicy;
    private final Clock clock;

    public NetworkPolicyService(
        NetworkAllowlistRepository allowlist,
        ProjectService projects,
        AuditService audit,
        UrlPolicy urlPolicy,
        Clock clock
    ) {
        this.allowlist = allowlist;
        this.projects = projects;
        this.audit = audit;
        this.urlPolicy = urlPolicy;
        this.clock = clock;
    }

    /** Validates a URL for the project; throws 400 URL_REJECTED. */
    @Transactional(readOnly = true)
    public URI validate(UUID projectId, String url) {
        return urlPolicy.validate(
            url,
            projects.allowedDomains(projectId),
            currentAllowlist()
        );
    }

    @Transactional(readOnly = true)
    public URI validateRedirect(UUID projectId, URI from, String location) {
        return urlPolicy.validateRedirect(
            from,
            location,
            projects.allowedDomains(projectId),
            currentAllowlist()
        );
    }

    @Transactional(readOnly = true)
    public List<AllowlistEntry> list() {
        return allowlist
            .findTop500ByOrderByCreatedAtAsc()
            .stream()
            .map(NetworkPolicyService::view)
            .toList();
    }

    @Transactional
    public AllowlistEntry add(
        String kind,
        String value,
        String description,
        UUID actor
    ) {
        String k =
            kind == null ? "" : kind.trim().toUpperCase(java.util.Locale.ROOT);
        String normalized;
        if (NetworkAllowlistEntity.CIDR.equals(k)) {
            Cidr cidr = Cidr.parse(value);
            InetAddress network = cidr.networkAddress();
            if (
                UrlPolicy.isForbidden(network) || !UrlPolicy.isPrivate(network)
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Only private ranges can be approved (loopback, link-local and metadata ranges never can)"
                );
            }
            normalized = cidr.toString();
        } else if (NetworkAllowlistEntity.HOST.equals(k)) {
            normalized = UrlPolicy.normalizeDomainPattern(value);
        } else {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "kind must be CIDR or HOST"
            );
        }
        if (allowlist.existsByKindAndValue(k, normalized)) {
            throw new QaiException(ErrorCode.CONFLICT, "Entry already exists");
        }
        if (allowlist.count() >= MAX_ENTRIES) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Allowlist is limited to " + MAX_ENTRIES + " entries"
            );
        }
        NetworkAllowlistEntity entity = new NetworkAllowlistEntity(
            Ids.newId(),
            k,
            normalized,
            description,
            actor,
            clock.instant().truncatedTo(ChronoUnit.MICROS)
        );
        allowlist.save(entity);
        audit.record(
            Actor.user(actor),
            "network.allowlist_add",
            "NETWORK_ALLOWLIST",
            entity.getId().toString(),
            null,
            Outcome.SUCCESS,
            Map.of("kind", k, "value", normalized)
        );
        return view(entity);
    }

    @Transactional
    public void remove(UUID id, UUID actor) {
        NetworkAllowlistEntity entity = allowlist
            .findById(id)
            .orElseThrow(() -> QaiException.notFound("Allowlist entry", id));
        allowlist.delete(entity);
        audit.record(
            Actor.user(actor),
            "network.allowlist_remove",
            "NETWORK_ALLOWLIST",
            id.toString(),
            null,
            Outcome.SUCCESS,
            Map.of("kind", entity.getKind(), "value", entity.getValue())
        );
    }

    private UrlPolicy.NetworkAllowlist currentAllowlist() {
        List<NetworkAllowlistEntity> entries =
            allowlist.findTop500ByOrderByCreatedAtAsc();
        if (entries.isEmpty()) {
            return UrlPolicy.NetworkAllowlist.NONE;
        }
        List<Cidr> cidrs = entries
            .stream()
            .filter(e -> NetworkAllowlistEntity.CIDR.equals(e.getKind()))
            .map(e -> Cidr.parse(e.getValue()))
            .toList();
        List<String> hosts = entries
            .stream()
            .filter(e -> NetworkAllowlistEntity.HOST.equals(e.getKind()))
            .map(NetworkAllowlistEntity::getValue)
            .toList();
        return new StaticAllowlist(cidrs, hosts);
    }

    private record StaticAllowlist(
        Collection<Cidr> cidrs,
        Collection<String> hosts
    ) implements UrlPolicy.NetworkAllowlist {
        @Override
        public boolean allowsHost(String host) {
            return UrlPolicy.matchesAnyDomain(host, hosts);
        }

        @Override
        public boolean allowsAddress(InetAddress address) {
            return cidrs.stream().anyMatch(c -> c.contains(address));
        }
    }

    private static AllowlistEntry view(NetworkAllowlistEntity e) {
        return new AllowlistEntry(
            e.getId(),
            e.getKind(),
            e.getValue(),
            e.getDescription(),
            e.getApprovedBy(),
            e.getCreatedAt()
        );
    }
}
