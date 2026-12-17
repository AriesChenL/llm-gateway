package com.lynn.gateway.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class AdminScopeTest {

    @Test
    void mapsEndpointsToExpectedScopes() {
        assertThat(AdminScope.requiredScope("GET", "/admin/auth/whoami")).isEqualTo(AdminScope.READ);
        assertThat(AdminScope.requiredScope("GET", "/admin/logs")).isEqualTo(AdminScope.READ);
        assertThat(AdminScope.requiredScope("GET", "/admin/sessions/detail")).isEqualTo(AdminScope.READ);

        assertThat(AdminScope.requiredScope("POST", "/admin/users")).isEqualTo(AdminScope.KEYS);
        assertThat(AdminScope.requiredScope("POST", "/admin/users/1/keys")).isEqualTo(AdminScope.KEYS);
        assertThat(AdminScope.requiredScope("DELETE", "/admin/keys/9")).isEqualTo(AdminScope.KEYS);

        assertThat(AdminScope.requiredScope("PUT", "/admin/models/fallback-policy")).isEqualTo(AdminScope.ROUTING);
        assertThat(AdminScope.requiredScope("POST", "/admin/channels/3/test")).isEqualTo(AdminScope.ROUTING);
        assertThat(AdminScope.requiredScope("POST", "/admin/channels/2/reset-breaker")).isEqualTo(AdminScope.ROUTING);
        assertThat(AdminScope.requiredScope("PUT", "/admin/sessions/settings")).isEqualTo(AdminScope.ROUTING);

        assertThat(AdminScope.requiredScope("POST", "/admin/ops/config/import")).isEqualTo(AdminScope.ADMIN);
        assertThat(AdminScope.requiredScope("GET", "/admin/tokens")).isEqualTo(AdminScope.ADMIN);
        assertThat(AdminScope.requiredScope("POST", "/admin/tokens")).isEqualTo(AdminScope.ADMIN);
        assertThat(AdminScope.requiredScope("DELETE", "/admin/tokens/1")).isEqualTo(AdminScope.ADMIN);
    }

    @Test
    void permitsFollowsHierarchyAndMasterBypass() {
        AdminPrincipal readOnly = new AdminPrincipal(false, 1L, "ro", Set.of("read"), null);
        AdminPrincipal keysAgent = new AdminPrincipal(false, 2L, "keys-bot", Set.of("keys"), null);
        AdminPrincipal routingAgent = new AdminPrincipal(false, 3L, "ops-bot", Set.of("routing"), null);
        AdminPrincipal adminAgent = new AdminPrincipal(false, 4L, "root-bot", Set.of("admin"), null);

        assertThat(AdminScope.permits(readOnly, AdminScope.READ)).isTrue();
        assertThat(AdminScope.permits(readOnly, AdminScope.KEYS)).isFalse();
        assertThat(AdminScope.permits(readOnly, AdminScope.ROUTING)).isFalse();
        assertThat(AdminScope.permits(readOnly, AdminScope.ADMIN)).isFalse();

        // keys / routing 均隐含只读权限，但不互相越权，也不能管 tokens
        assertThat(AdminScope.permits(keysAgent, AdminScope.READ)).isTrue();
        assertThat(AdminScope.permits(keysAgent, AdminScope.KEYS)).isTrue();
        assertThat(AdminScope.permits(keysAgent, AdminScope.ROUTING)).isFalse();
        assertThat(AdminScope.permits(keysAgent, AdminScope.ADMIN)).isFalse();

        assertThat(AdminScope.permits(routingAgent, AdminScope.READ)).isTrue();
        assertThat(AdminScope.permits(routingAgent, AdminScope.ROUTING)).isTrue();
        assertThat(AdminScope.permits(routingAgent, AdminScope.KEYS)).isFalse();

        // admin 与 master 拥有全部权限
        assertThat(AdminScope.permits(adminAgent, AdminScope.ADMIN)).isTrue();
        assertThat(AdminScope.permits(adminAgent, AdminScope.KEYS)).isTrue();
        assertThat(AdminScope.permits(AdminPrincipal.MASTER, AdminScope.ADMIN)).isTrue();
    }
}
