package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class ProtocolRegistryTest {

    private final ProtocolRegistry registry = new ProtocolRegistry(List.of(
            new OpenAiChatAdapter(),
            new OpenAiResponsesAdapter(),
            new AnthropicMessagesAdapter(),
            new GeminiGenerateContentAdapter(),
            new DeepSeekChatAdapter(),
            new GlmChatAdapter()));

    @Test
    void supportsAllSixFirstClassProtocolsCaseInsensitively() {
        assertThat(registry.supportedIds())
                .containsExactly("anthropic", "deepseek", "gemini", "glm", "openai", "openai_responses");
        assertThat(registry.require("GEMINI").protocol()).isEqualTo(Protocol.GEMINI);
        assertThat(registry.require(" DeepSeek ").protocol()).isEqualTo(Protocol.DEEPSEEK);
        assertThat(registry.require("GLM").protocol()).isEqualTo(Protocol.GLM);
        assertThat(registry.require("openai").protocol()).isEqualTo(Protocol.OPENAI);
        assertThat(registry.require(" OpenAI_Responses ").protocol()).isEqualTo(Protocol.OPENAI_RESPONSES);
        assertThat(registry.require("anthropic").protocol()).isEqualTo(Protocol.ANTHROPIC);
    }

    @Test
    void rejectsUnknownProtocolWithSortedSupportedList() {
        assertThatThrownBy(() -> registry.require("cohere"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("protocol must be one of [anthropic, deepseek, gemini, glm, openai, openai_responses]");
    }

    @Test
    void exposesIngressCapabilityAndSdkProbeDefaultsPolymorphically() {
        assertThat(registry.ingressIds()).containsExactly("anthropic", "openai", "openai_responses");
        assertThat(registry.requireIngress("OPENAI").protocol()).isEqualTo(Protocol.OPENAI);
        assertThat(registry.requireIngress("openai_responses").protocol()).isEqualTo(Protocol.OPENAI_RESPONSES);
        assertThat(registry.requireIngress("anthropic").protocol()).isEqualTo(Protocol.ANTHROPIC);

        // 非入口上游协议默认通过官方 SDK 探活/拉取模型，无需在 ChannelTester 中硬编码分支
        assertThat(registry.findIngress("gemini")).isEmpty();
        assertThat(registry.findIngress("deepseek")).isEmpty();
        assertThat(registry.findIngress("glm")).isEmpty();
        assertThatThrownBy(() -> registry.requireIngress("gemini"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("ingress protocol must be one of [anthropic, openai, openai_responses]");

        assertThat(registry.require("openai").usesSdkForAdminProbe()).isFalse();
        assertThat(registry.require("openai_responses").usesSdkForAdminProbe()).isFalse();
        assertThat(registry.require("anthropic").usesSdkForAdminProbe()).isFalse();
        assertThat(registry.require("gemini").usesSdkForAdminProbe()).isTrue();
        assertThat(registry.require("deepseek").usesSdkForAdminProbe()).isTrue();
        assertThat(registry.require("glm").usesSdkForAdminProbe()).isTrue();
    }

    @Test
    void preparesPassthroughBodyWithoutMutatingOriginalRequest() {
        ProtocolAdapter openai = registry.require("openai");
        ObjectNode original = JsonNodeFactory.instance.objectNode();
        original.put("model", "gpt-4o");
        original.put("stream", true);
        ObjectNode streamOptions = original.putObject("stream_options");
        streamOptions.put("custom", true);

        ObjectNode prepared = openai.preparePassthroughBody(original, "gpt-4o-upstream", true);
        assertThat(prepared.path("model").asString()).isEqualTo("gpt-4o-upstream");
        assertThat(prepared.path("stream_options").path("include_usage").asBoolean()).isTrue();
        assertThat(prepared.path("stream_options").path("custom").asBoolean()).isTrue();

        // 原请求体与嵌套 stream_options 不受 failover 改写污染
        assertThat(original.path("model").asString()).isEqualTo("gpt-4o");
        assertThat(original.path("stream_options").has("include_usage")).isFalse();
    }

    @Test
    void buildsSanitizedHeadersPlaygroundBodiesAndStopReasonsPerAdapter() {
        ProtocolAdapter anthropic = registry.require("anthropic");
        Map<String, String> anthropicHeaders = anthropic.sanitizedIngressHeaders(true);
        assertThat(anthropicHeaders).containsEntry("x-api-key", "sk-ant-****playground")
                .containsEntry("anthropic-version", "2023-06-01")
                .containsEntry("Accept", "text/event-stream");
        assertThat(anthropic.formatStopReason(StopReason.STOP)).isEqualTo("end_turn");
        assertThat(anthropic.formatStopReason(StopReason.LENGTH)).isEqualTo("max_tokens");
        assertThat(anthropic.formatStopReason(StopReason.TOOL_CALLS)).isEqualTo("tool_use");

        CanonicalRequest req = new CanonicalRequest(
                "claude-sonnet-4",
                false,
                List.of(new CanonicalMessage(CanonicalMessage.Role.SYSTEM, List.of(new ContentPart.TextPart("Be concise.")))),
                List.of(new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("Hello")))),
                List.of(),
                null,
                null,
                null,
                null,
                List.of(),
                Map.of());
        ObjectNode cachedBody = anthropic.buildPlaygroundRequest(req, true);
        assertThat(cachedBody.path("system").get(0).path("cache_control").path("type").asString())
                .isEqualTo("ephemeral");
        assertThat(cachedBody.path("messages").get(0).path("content").get(0).path("cache_control").path("type").asString())
                .isEqualTo("ephemeral");

        ProtocolAdapter responses = registry.require("openai_responses");
        assertThat(responses.formatStopReason(StopReason.STOP)).isEqualTo("completed");
        assertThat(responses.formatStopReason(StopReason.LENGTH)).isEqualTo("incomplete");
        ObjectNode responsesBody = responses.buildPlaygroundRequest(req, false);
        assertThat(responsesBody.path("instructions").asString()).isEqualTo("Be concise.");

        // ImagePart.resolveUrl 统一 URL 与 base64 data URI 组装
        ContentPart.ImagePart direct = new ContentPart.ImagePart(null, null, "https://example.com/a.png");
        ContentPart.ImagePart base64 = new ContentPart.ImagePart("image/webp", "AQID", null);
        assertThat(direct.resolveUrl()).isEqualTo("https://example.com/a.png");
        assertThat(base64.resolveUrl()).isEqualTo("data:image/webp;base64,AQID");
    }
}
