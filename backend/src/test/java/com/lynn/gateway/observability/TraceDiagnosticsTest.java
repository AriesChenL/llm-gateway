package com.lynn.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.GeminiGenerateContentAdapter;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class TraceDiagnosticsTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final TraceDiagnostics diagnostics = new TraceDiagnostics(TraceProperties.defaults(), json);
    private final OpenAiChatAdapter openai = new OpenAiChatAdapter();
    private final OpenAiResponsesAdapter responses = new OpenAiResponsesAdapter();
    private final AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
    private final GeminiGenerateContentAdapter gemini = new GeminiGenerateContentAdapter();
    private final GlmChatAdapter glm = new GlmChatAdapter();

    private ObjectNode obj(String raw) {
        return (ObjectNode) json.readTree(raw);
    }

    @Test
    void openAiMultiTurnKeepsSystemAndPrefixHashStableWhileMessageCountGrows() {
        ObjectNode turn1 = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "You are a concise assistant."},
                    {"role": "user", "content": "hello"}
                  ]
                }
                """);
        ObjectNode turn2 = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "You are a concise assistant."},
                    {"role": "user", "content": "hello"},
                    {"role": "assistant", "content": "hi there"},
                    {"role": "user", "content": "tell me more"}
                  ]
                }
                """);
        ObjectNode changedSys = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "You are a concise assistant. Time: 14:01"},
                    {"role": "user", "content": "hello"}
                  ]
                }
                """);

        TracePrefixSnapshot s1 = diagnostics.captureBody(openai, turn1);
        TracePrefixSnapshot s2 = diagnostics.captureBody(openai, turn2);
        TracePrefixSnapshot s3 = diagnostics.captureBody(openai, changedSys);

        assertThat(s1.systemHash()).hasSize(12);
        assertThat(s1.prefixHash()).hasSize(12);
        assertThat(s1.messageCount()).isEqualTo(2);
        assertThat(s2.systemHash()).isEqualTo(s1.systemHash());
        assertThat(s2.prefixHash()).isEqualTo(s1.prefixHash());
        assertThat(s2.messageCount()).isEqualTo(4);

        assertThat(s3.systemHash()).isNotEqualTo(s1.systemHash());
        assertThat(s3.prefixHash()).isNotEqualTo(s1.prefixHash());
    }

    @Test
    void toolsChangeInvalidatesPrefixHashWithoutChangingSystemHash() {
        ObjectNode withoutTools = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "sys"},
                    {"role": "user", "content": "hi"}
                  ]
                }
                """);
        ObjectNode withTools = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "sys"},
                    {"role": "user", "content": "hi"}
                  ],
                  "tools": [{"type": "function", "function": {"name": "get_weather"}}]
                }
                """);

        TracePrefixSnapshot a = diagnostics.captureBody(openai, withoutTools);
        TracePrefixSnapshot b = diagnostics.captureBody(openai, withTools);

        assertThat(b.systemHash()).isEqualTo(a.systemHash());
        assertThat(b.prefixHash()).isNotEqualTo(a.prefixHash());
    }

    @Test
    void systemHashMatchesAcrossProtocolsAndIgnoresAnthropicCacheControlMovement() {
        ObjectNode openaiBody = obj("""
                {"model":"m","messages":[{"role":"system","content":"Same prompt"},{"role":"user","content":"q1"}]}
                """);
        ObjectNode responsesBody = obj("""
                {"model":"m","instructions":"Same prompt","input":[{"role":"user","content":"q1"}]}
                """);
        ObjectNode anthropicTurn1 = obj("""
                {
                  "model": "claude-sonnet-4-6",
                  "system": [{"type": "text", "text": "Same prompt", "cache_control": {"type": "ephemeral"}}],
                  "messages": [
                    {"role": "user", "content": [{"type": "text", "text": "q1", "cache_control": {"type": "ephemeral"}}]}
                  ]
                }
                """);
        ObjectNode anthropicTurn2 = obj("""
                {
                  "model": "claude-sonnet-4-6",
                  "system": [{"type": "text", "text": "Same prompt", "cache_control": {"type": "ephemeral"}}],
                  "messages": [
                    {"role": "user", "content": [{"type": "text", "text": "q1"}]},
                    {"role": "assistant", "content": [{"type": "text", "text": "a1"}]},
                    {"role": "user", "content": [{"type": "text", "text": "q2", "cache_control": {"type": "ephemeral"}}]}
                  ]
                }
                """);
        ObjectNode geminiBody = obj("""
                {
                  "systemInstruction": {"parts": [{"text": "Same prompt"}]},
                  "contents": [{"role": "user", "parts": [{"text": "q1"}]}]
                }
                """);

        TracePrefixSnapshot sOpenAi = diagnostics.captureBody(openai, openaiBody);
        TracePrefixSnapshot sResp = diagnostics.captureBody(responses, responsesBody);
        TracePrefixSnapshot sAnth1 = diagnostics.captureBody(anthropic, anthropicTurn1);
        TracePrefixSnapshot sAnth2 = diagnostics.captureBody(anthropic, anthropicTurn2);
        TracePrefixSnapshot sGem = diagnostics.captureBody(gemini, geminiBody);

        assertThat(sResp.systemHash()).isEqualTo(sOpenAi.systemHash());
        assertThat(sAnth1.systemHash()).isEqualTo(sOpenAi.systemHash());
        assertThat(sGem.systemHash()).isEqualTo(sOpenAi.systemHash());

        assertThat(sAnth2.prefixHash()).isEqualTo(sAnth1.prefixHash());
        assertThat(sAnth1.messageCount()).isEqualTo(2);
        assertThat(sAnth2.messageCount()).isEqualTo(4);
        assertThat(sResp.messageCount()).isEqualTo(2);
        assertThat(sGem.messageCount()).isEqualTo(2);
    }

    @Test
    void captureUpstreamProducesWirePreviewAndMatchesPassthroughHashes() {
        CanonicalRequest ir = new CanonicalRequest(
                "glm-5.4",
                true,
                List.of(new CanonicalMessage(CanonicalMessage.Role.SYSTEM, List.of(new ContentPart.TextPart("You are GLM")))),
                List.of(
                        new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("first question"))),
                        new CanonicalMessage(CanonicalMessage.Role.ASSISTANT, List.of(new ContentPart.TextPart("first answer"))),
                        new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("second question")))),
                List.of(), null, null, null, null, List.of(), Map.of());

        TracePrefixSnapshot fromSdk = diagnostics.captureUpstream(glm, ir);
        TracePrefixSnapshot fromPassthrough = diagnostics.captureBody(glm, glm.encodeRequest(ir));

        assertThat(fromSdk.systemHash()).isEqualTo(fromPassthrough.systemHash());
        assertThat(fromSdk.prefixHash()).isEqualTo(fromPassthrough.prefixHash());
        assertThat(fromSdk.messageCount()).isEqualTo(4);
        assertThat(fromSdk.requestPreview()).contains("\"model\":\"glm-5.4\"").contains("second question");
    }

    @Test
    void redactsBase64ImagesWithoutMutatingOriginalBodyOrCollidingHashes() {
        String imgA = "A".repeat(200);
        String imgB = "B".repeat(200);
        ObjectNode reqA = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [{
                    "role": "user",
                    "content": [{"type": "image_url", "image_url": {"url": "data:image/png;base64,%s"}}]
                  }]
                }
                """.formatted(imgA));
        ObjectNode reqB = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [{
                    "role": "user",
                    "content": [{"type": "image_url", "image_url": {"url": "data:image/png;base64,%s"}}]
                  }]
                }
                """.formatted(imgB));

        TracePrefixSnapshot snapA = diagnostics.captureBody(openai, reqA);
        TracePrefixSnapshot snapB = diagnostics.captureBody(openai, reqB);

        // 原始请求体绝不能被脱敏逻辑修改
        assertThat(reqA.at("/messages/0/content/0/image_url/url").asString("")).endsWith(imgA);
        // 预览中已脱敏，但哈希依然能区分两张不同图片
        assertThat(snapA.requestPreview()).contains("data:image/png;base64,<redacted: 200 chars>").doesNotContain(imgA);
        assertThat(snapA.prefixHash()).isNotEqualTo(snapB.prefixHash());
    }

    @Test
    void respectsStoreRequestPreviewToggleAndMaxPreviewChars() {
        ObjectNode body = obj("""
                {
                  "model": "gpt-4.1",
                  "messages": [
                    {"role": "system", "content": "sys"},
                    {"role": "user", "content": "%s"}
                  ]
                }
                """.formatted("x".repeat(2000)));

        TraceDiagnostics disabled = new TraceDiagnostics(new TraceProperties(false, 1024), json);
        TracePrefixSnapshot snapDisabled = disabled.captureBody(openai, body);
        assertThat(snapDisabled.systemHash()).isNotNull();
        assertThat(snapDisabled.prefixHash()).isNotNull();
        assertThat(snapDisabled.messageCount()).isEqualTo(2);
        assertThat(snapDisabled.requestPreview()).isNull();

        TraceDiagnostics capped = new TraceDiagnostics(new TraceProperties(true, 512), json);
        TracePrefixSnapshot snapCapped = capped.captureBody(openai, body);
        assertThat(snapCapped.requestPreview()).isNotNull();
        assertThat(snapCapped.requestPreview().length()).isLessThanOrEqualTo(512);
        assertThat(snapCapped.requestPreview()).contains("... [truncated, total ");
    }
}
