package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WebConfigTest {

    private static final String HTML = "text/html,application/xhtml+xml";

    @Test
    void clientRoutesFallBackToIndex() {
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("clusters/abc", HTML)).isTrue();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("clusters/abc/topics/orders", HTML)).isTrue();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("", HTML)).isTrue();
    }

    @Test
    void aDotInATopicOrGroupNameIsNotAFileExtension() {
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("w/local/clusters/c/topics/orders.dlq", HTML)).isTrue();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("w/local/clusters/c/groups/billing.v2", HTML)).isTrue();
    }

    @Test
    void apiHealthAndAssetsDoNot() {
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("api/v1/nope", HTML)).isFalse();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("api", HTML)).isFalse();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("health/nope", HTML)).isFalse();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("assets/app.js", HTML)).isFalse();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("favicon.ico", HTML)).isFalse();
    }

    @Test
    void onlyHtmlRequestsFallBack() {
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("clusters/abc", "application/json")).isFalse();
        assertThat(WebConfig.SpaFallbackResolver.isSpaRoute("clusters/abc", null)).isFalse();
    }
}
