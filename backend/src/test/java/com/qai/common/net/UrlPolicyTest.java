package com.qai.common.net;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class UrlPolicyTest {

    /** Deterministic DNS: no network access in unit tests. */
    private static final Map<String, String> DNS = Map.of(
        "app.example.com",
        "93.184.215.14",
        "qa.example.com",
        "93.184.215.15",
        "evil.example.org",
        "93.184.215.16",
        "internal.example.com",
        "10.20.30.40",
        "rebind.example.com",
        "127.0.0.1",
        "meta.example.com",
        "169.254.169.254",
        "v6local.example.com",
        "fd12:3456::1"
    );

    private final UrlPolicy policy = new UrlPolicy(host -> {
        String ip = DNS.get(host);
        if (ip == null) {
            if (host.matches("[0-9.]+") || host.contains(":")) {
                return new InetAddress[] { InetAddress.getByName(host) }; // literals only
            }
            throw new UnknownHostException(host);
        }
        return new InetAddress[] { InetAddress.getByName(ip) };
    });

    private final List<String> domains = List.of(
        "app.example.com",
        "*.example.com"
    );

    @Test
    void acceptsPublicHostInAllowedDomains() {
        assertThat(
            policy.validate(
                "https://app.example.com/login?x=1",
                domains,
                UrlPolicy.NetworkAllowlist.NONE
            )
        ).hasHost("app.example.com");
        assertThat(
            policy.validate(
                "https://qa.example.com",
                domains,
                UrlPolicy.NetworkAllowlist.NONE
            )
        ).hasHost("qa.example.com");
    }

    @Test
    void rejectsHostOutsideAllowedDomains() {
        assertRejected(
            () ->
                policy.validate(
                    "https://evil.example.org",
                    domains,
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            "allowed domains"
        );
    }

    @Test
    void wildcardDoesNotMatchApexOrLookalike() {
        assertThat(
            UrlPolicy.matchesAnyDomain("example.com", List.of("*.example.com"))
        ).isFalse();
        assertThat(
            UrlPolicy.matchesAnyDomain(
                "badexample.com",
                List.of("*.example.com")
            )
        ).isFalse();
        assertThat(
            UrlPolicy.matchesAnyDomain(
                "a.b.example.com",
                List.of("*.example.com")
            )
        ).isTrue();
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "ftp://app.example.com/",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "https://user:pass@app.example.com/",
            "https://",
            "not a url",
        }
    )
    void rejectsBadSchemesUserInfoAndGarbage(String url) {
        assertRejected(
            () ->
                policy.validate(
                    url,
                    List.of(),
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            ""
        );
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "http://127.0.0.1/",
            "http://localhost.:8080/",
            "http://0.0.0.0/",
            "http://169.254.169.254/latest/meta-data/",
            "http://[::1]/",
            "http://[::ffff:127.0.0.1]/",
            "http://[fe80::1]/",
            "http://100.100.100.200/",
            "http://metadata.google.internal/computeMetadata/v1/",
            "http://rebind.example.com/",
            "http://meta.example.com/",
        }
    )
    void neverAllowsLoopbackLinkLocalOrMetadataEvenWhenAllowlisted(String url) {
        UrlPolicy.NetworkAllowlist everything =
            new UrlPolicy.NetworkAllowlist() {
                @Override
                public boolean allowsHost(String host) {
                    return true;
                }

                @Override
                public boolean allowsAddress(InetAddress address) {
                    return true;
                }
            };
        UrlPolicy local = new UrlPolicy(host -> {
            if (host.equals("localhost")) {
                return new InetAddress[] { InetAddress.getByName("127.0.0.1") };
            }
            return policyResolve(host);
        });
        assertRejected(() -> local.validate(url, List.of(), everything), "");
    }

    @Test
    void privateAddressNeedsAdministratorApproval() {
        assertRejected(
            () ->
                policy.validate(
                    "https://internal.example.com",
                    domains,
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            "private address"
        );
        assertRejected(
            () ->
                policy.validate(
                    "http://[fd12:3456::1]/",
                    List.of(),
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            "private"
        );

        Cidr approved = Cidr.parse("10.20.0.0/16");
        UrlPolicy.NetworkAllowlist allowlist =
            new UrlPolicy.NetworkAllowlist() {
                @Override
                public boolean allowsHost(String host) {
                    return false;
                }

                @Override
                public boolean allowsAddress(InetAddress address) {
                    return approved.contains(address);
                }
            };
        assertThat(
            policy.validate("https://internal.example.com", domains, allowlist)
        ).hasHost("internal.example.com");
    }

    @Test
    void redirectsAreValidatedLikeUrls() {
        var from = policy.validate(
            "https://app.example.com/start",
            domains,
            UrlPolicy.NetworkAllowlist.NONE
        );
        assertThat(
            policy
                .validateRedirect(
                    from,
                    "/next",
                    domains,
                    UrlPolicy.NetworkAllowlist.NONE
                )
                .toString()
        ).isEqualTo("https://app.example.com/next");
        assertRejected(
            () ->
                policy.validateRedirect(
                    from,
                    "http://169.254.169.254/",
                    domains,
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            ""
        );
        assertRejected(
            () ->
                policy.validateRedirect(
                    from,
                    "https://evil.example.org/",
                    domains,
                    UrlPolicy.NetworkAllowlist.NONE
                ),
            "allowed domains"
        );
    }

    @Test
    void domainPatternsAreNormalizedAndValidated() {
        assertThat(
            UrlPolicy.normalizeDomainPattern(" *.Example.COM ")
        ).isEqualTo("*.example.com");
        for (String bad : List.of(
            "",
            "*",
            "*.com.",
            "exa mple.com",
            "http://example.com",
            "example",
            "*.*.example.com"
        )) {
            assertThatThrownBy(() -> UrlPolicy.normalizeDomainPattern(bad))
                .isInstanceOf(QaiException.class)
                .extracting(e -> ((QaiException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        }
    }

    @Test
    void cidrParsingAndMatching() throws Exception {
        Cidr cidr = Cidr.parse("192.168.1.77/24");
        assertThat(cidr.toString()).isEqualTo("192.168.1.0/24");
        assertThat(
            cidr.contains(InetAddress.getByName("192.168.1.200"))
        ).isTrue();
        assertThat(
            cidr.contains(InetAddress.getByName("192.168.2.1"))
        ).isFalse();
        assertThat(
            Cidr.parse("fd00::/8").contains(
                InetAddress.getByName("fd12:3456::1")
            )
        ).isTrue();
        for (String bad : List.of(
            "10.0.0.0",
            "10.0.0.0/33",
            "host.example.com/24",
            "10.0.0/8",
            "/8"
        )) {
            assertThatThrownBy(() -> Cidr.parse(bad)).isInstanceOf(
                QaiException.class
            );
        }
    }

    private InetAddress[] policyResolve(
        String host
    ) throws UnknownHostException {
        String ip = DNS.get(host);
        if (ip != null) {
            return new InetAddress[] { InetAddress.getByName(ip) };
        }
        if (host.matches("[0-9.]+") || host.contains(":")) {
            return new InetAddress[] { InetAddress.getByName(host) };
        }
        throw new UnknownHostException(host);
    }

    private static void assertRejected(
        org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
        String messagePart
    ) {
        assertThatThrownBy(call)
            .isInstanceOf(QaiException.class)
            .satisfies(e -> {
                assertThat(((QaiException) e).code()).isEqualTo(
                    ErrorCode.URL_REJECTED
                );
                assertThat(e.getMessage()).contains(messagePart);
            });
    }
}
