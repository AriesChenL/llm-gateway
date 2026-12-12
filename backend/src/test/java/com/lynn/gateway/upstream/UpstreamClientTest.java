package com.lynn.gateway.upstream;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.junit.jupiter.api.Test;

class UpstreamClientTest {

    @Test
    void appendsFullProtocolPathForStandardBaseUrls() {
        assertThat(UpstreamClient.resolveUri("https://api.openai.com", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://api.openai.com/v1/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://api.openai.com", "/v1/responses"))
                .isEqualTo(URI.create("https://api.openai.com/v1/responses"));
        assertThat(UpstreamClient.resolveUri("https://api.openai.com/", "/v1/models"))
                .isEqualTo(URI.create("https://api.openai.com/v1/models"));
        assertThat(UpstreamClient.resolveUri("https://api.anthropic.com", "/v1/messages"))
                .isEqualTo(URI.create("https://api.anthropic.com/v1/messages"));
        assertThat(UpstreamClient.resolveUri("https://api.deepseek.com", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://api.deepseek.com/v1/chat/completions"));
        // 反向代理子路径（非版本/openai 结尾）仍按原约定追加 /v1
        assertThat(UpstreamClient.resolveUri("https://relay-sg.example.com/proxy", "/v1/messages"))
                .isEqualTo(URI.create("https://relay-sg.example.com/proxy/v1/messages"));
        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/anthropic", "/v1/messages"))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/anthropic/v1/messages"));
    }

    @Test
    void avoidsDuplicateV1ForGeminiGlmAndVersionedBaseUrls() {
        // Google Gemini OpenAI 兼容接口：不追加多余 /v1
        assertThat(UpstreamClient.resolveUri("https://generativelanguage.googleapis.com/v1beta/openai", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://generativelanguage.googleapis.com/v1beta/openai/", "/v1/models"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/openai/models"));

        // 智谱 GLM BigModel 接口（/v4）：不追加多余 /v1
        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/paas/v4", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/paas/v4/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/paas/v4/", "/v1/models"))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/paas/v4/models"));

        // 用户误填或中转站/Ollama 自带 /v1、/v3 等版本后缀时避免双 /v1/v1
        assertThat(UpstreamClient.resolveUri("https://api.openai.com/v1", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://api.openai.com/v1/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://api.openai.com/v1", "/v1/responses"))
                .isEqualTo(URI.create("https://api.openai.com/v1/responses"));
        assertThat(UpstreamClient.resolveUri("https://api.openai.com/v1/", "/v1/responses"))
                .isEqualTo(URI.create("https://api.openai.com/v1/responses"));
        assertThat(UpstreamClient.resolveUri("https://api.anthropic.com/v1/", "/v1/messages"))
                .isEqualTo(URI.create("https://api.anthropic.com/v1/messages"));
        assertThat(UpstreamClient.resolveUri("http://localhost:11434/v1", "/v1/chat/completions"))
                .isEqualTo(URI.create("http://localhost:11434/v1/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://ark.cn-beijing.volces.com/api/v3", "/v1/chat/completions"))
                .isEqualTo(URI.create("https://ark.cn-beijing.volces.com/api/v3/chat/completions"));
    }

    @Test
    void resolvesNativeGeminiDeepSeekAndGlmPathsCleanly() {
        assertThat(UpstreamClient.resolveUri("https://generativelanguage.googleapis.com",
                "/v1beta/models/gemini-2.5-pro:generateContent"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent"));
        assertThat(UpstreamClient.resolveUri("https://generativelanguage.googleapis.com/v1beta",
                "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"))
                .isEqualTo(URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertThat(UpstreamClient.resolveUri("https://api.deepseek.com", "/chat/completions"))
                .isEqualTo(URI.create("https://api.deepseek.com/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://api.deepseek.com", "/models"))
                .isEqualTo(URI.create("https://api.deepseek.com/models"));
        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/paas/v4", "/chat/completions"))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/paas/v4/chat/completions"));
    }

    @Test
    void normalizesSdkBaseUrlsWithoutDuplicatingOrWipingHost() {
        assertThat(UpstreamUrls.normalizeOpenAiSdkBaseUrl("https://api.openai.com/"))
                .isEqualTo("https://api.openai.com/v1");
        assertThat(UpstreamUrls.normalizeOpenAiSdkBaseUrl("https://api.openai.com/v1/"))
                .isEqualTo("https://api.openai.com/v1");
        assertThat(UpstreamUrls.normalizeOpenAiSdkBaseUrl("https://generativelanguage.googleapis.com/v1beta/openai/"))
                .isEqualTo("https://generativelanguage.googleapis.com/v1beta/openai");
        assertThat(UpstreamUrls.normalizeOpenAiSdkBaseUrl("https://open.bigmodel.cn/api/paas/v4"))
                .isEqualTo("https://open.bigmodel.cn/api/paas/v4");

        assertThat(UpstreamUrls.stripTrailingV1("https://api.anthropic.com/v1/"))
                .isEqualTo("https://api.anthropic.com");
        assertThat(UpstreamUrls.stripTrailingV1("https://api.anthropic.com"))
                .isEqualTo("https://api.anthropic.com");

        assertThat(UpstreamUrls.stripGeminiVersionSuffix("https://generativelanguage.googleapis.com/v1beta/"))
                .isEqualTo("https://generativelanguage.googleapis.com");
        assertThat(UpstreamUrls.stripGeminiVersionSuffix("https://generativelanguage.googleapis.com/v1"))
                .isEqualTo("https://generativelanguage.googleapis.com");
        assertThat(UpstreamUrls.stripGeminiVersionSuffix("https://generativelanguage.googleapis.com/"))
                .isEqualTo("https://generativelanguage.googleapis.com");
    }
}
