package com.lynn.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ClientAppDetectorTest {

    @Test
    void detectsPopularCodingAgentsAndSdks() {
        assertThat(ClientAppDetector.detect("claude-code/2.1.3", null, null)).isEqualTo("Claude Code");
        assertThat(ClientAppDetector.detect("codex_cli_rs/0.24.0", null, null)).isEqualTo("Codex");
        assertThat(ClientAppDetector.detect("Mozilla/5.0", "Cursor", null)).isEqualTo("Cursor");
        assertThat(ClientAppDetector.detect("opencode/1.0", null, null)).isEqualTo("OpenCode");
        assertThat(ClientAppDetector.detect("OpenAI/Python 1.68.0", null, null)).isEqualTo("Python SDK");
        assertThat(ClientAppDetector.detect("anthropic-typescript/0.39.0", null, null)).isEqualTo("Node SDK");
        assertThat(ClientAppDetector.detect("curl/8.7.1", null, null)).isEqualTo("curl");
        assertThat(ClientAppDetector.detect("MyInternalAgent/2.0 (linux)", null, null)).isEqualTo("MyInternalAgent");
        assertThat(ClientAppDetector.detect(null, null, null)).isNull();
    }
}
