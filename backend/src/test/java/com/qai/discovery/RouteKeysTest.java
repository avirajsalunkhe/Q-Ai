package com.qai.discovery;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RouteKeysTest {

    @Test
    void urlsOfOneLogicalPageShareARouteKey() {
        assertThat(
            RouteKeys.routeKey("https://App.example.com/Inventory/Products/")
        ).isEqualTo("/inventory/products");
        assertThat(
            RouteKeys.routeKey(
                "https://app.example.com/inventory/products?view=list&page=2"
            )
        ).isEqualTo("/inventory/products");
        assertThat(
            RouteKeys.routeKey(
                "https://app.example.com/inventory/products/index.html"
            )
        ).isEqualTo("/inventory/products");
        assertThat(
            RouteKeys.routeKey("https://app.example.com/inventory/products/123")
        )
            .isEqualTo(
                RouteKeys.routeKey(
                    "https://app.example.com/inventory/products/456"
                )
            )
            .isEqualTo("/inventory/products/{id}");
        assertThat(
            RouteKeys.routeKey(
                "https://a.example/orders/3f2b8c1e-0a4d-4c55-9f60-1d2e3f4a5b6c/items"
            )
        ).isEqualTo("/orders/{id}/items");
        assertThat(RouteKeys.routeKey("https://a.example/")).isEqualTo("/");
    }

    @Test
    void readableSegmentsAreNotIds() {
        assertThat(
            RouteKeys.routeKey("https://a.example/release-notes-v2024/q1")
        ).isEqualTo("/release-notes-v2024/q1");
        assertThat(
            RouteKeys.routeKey(
                "https://a.example/files/01HZX3K9QW8M2N4P6R7S8T9V0A"
            )
        ).isEqualTo("/files/{id}");
    }

    @Test
    void clientSideRoutesAreKept() {
        assertThat(
            RouteKeys.routeKey("https://a.example/#/admin/users/42")
        ).isEqualTo("#/admin/users/{id}");
        assertThat(
            RouteKeys.routeKey("https://a.example/app#!/reports")
        ).isEqualTo("/app#/reports");
        assertThat(
            RouteKeys.routeKey("https://a.example/page#section-2")
        ).isEqualTo("/page");
    }

    @Test
    void canonicalUrlDropsUserInfoDefaultPortAndAnchors() {
        assertThat(
            RouteKeys.canonicalUrl(
                "HTTPS://user:pw@App.Example.com:443/a/b?x=1#top"
            )
        ).isEqualTo("https://app.example.com/a/b?x=1");
        assertThat(
            RouteKeys.canonicalUrl("http://h.example:8080/#/x")
        ).isEqualTo("http://h.example:8080/#/x");
        assertThat(RouteKeys.canonicalUrl("javascript:alert(1)")).isNull();
        assertThat(RouteKeys.canonicalUrl("/relative")).isNull();
    }

    @Test
    void slugsAreLowercaseUnderscoreNames() {
        assertThat(RouteKeys.slug("User Roles & Permissions")).isEqualTo(
            "user_roles_permissions"
        );
        assertThat(RouteKeys.slug("  Réglages  ")).isEqualTo("reglages");
        assertThat(RouteKeys.slug("2024 Reports")).isEqualTo("m_2024_reports");
        assertThat(RouteKeys.slug("***")).isEqualTo("module");
        assertThat(RouteKeys.slug("x".repeat(100))).hasSize(RouteKeys.MAX_SLUG);
    }

    @Test
    void detailRoutesAreRecognised() {
        assertThat(
            RouteKeys.isDetailRoute("/inventory/products/{id}")
        ).isTrue();
        assertThat(RouteKeys.isDetailRoute("/inventory/products")).isFalse();
    }
}
