package com.lynn.gateway.audit;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AdminAuditServiceTest {
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void redactsSecretsAndProxyCredentialsRecursively() {
        JsonNode raw = json.valueToTree(Map.of(
                "name", "prod-openai",
                "apiKey", "sk-super-secret-value",
                "proxyUrl", "http://alice:p@ssword@proxy.internal:8080",
                "nested", Map.of(
                        "secret", "whsec_123456",
                        "token", "tok_999",
                        "safeField", "keep-me")));
        JsonNode sanitized = AdminAuditService.sanitizeNode(raw);
        assertThat(sanitized.path("name").asString()).isEqualTo("prod-openai");
        assertThat(sanitized.path("apiKey").asString()).isEqualTo("***");
        assertThat(sanitized.path("proxyUrl").asString()).contains("****").doesNotContain("p@ssword");
        assertThat(sanitized.at("/nested/secret").asString()).isEqualTo("***");
        assertThat(sanitized.at("/nested/token").asString()).isEqualTo("***");
        assertThat(sanitized.at("/nested/safeField").asString()).isEqualTo("keep-me");
    }
}
