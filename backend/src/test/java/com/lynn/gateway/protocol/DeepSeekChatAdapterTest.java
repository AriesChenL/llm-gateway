package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class DeepSeekChatAdapterTest {
    private final DeepSeekChatAdapter deepseek = new DeepSeekChatAdapter();
    private final OpenAiChatAdapter openai = new OpenAiChatAdapter();
    private final AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void usesDeepSeekStandardPathsAndInjectsStreamUsageOption() {
        assertThat(deepseek.id()).isEqualTo("deepseek");
        assertThat(deepseek.path()).isEqualTo("/chat/completions");
        assertThat(deepseek.modelsPath()).isEqualTo("/models");

        ObjectNode streamBody = (ObjectNode) json.readTree("{}");
        deepseek.prepare(streamBody, true);
        assertThat(streamBody.path("stream_options").path("include_usage").asBoolean()).isTrue();
    }

    @Test
    void readsDeepSeekNativeCacheHitAndMissTokens() {
        Usage u = new Usage();
        deepseek.readUsage(json.readTree("""
                {
                  "usage": {
                    "prompt_tokens": 1000,
                    "completion_tokens": 120,
                    "prompt_cache_hit_tokens": 750,
                    "prompt_cache_miss_tokens": 250
                  }
                }"""), u);
        assertThat(u.cacheRead).isEqualTo(750);
        assertThat(u.input).isEqualTo(250);
        assertThat(u.cacheWrite).isZero();
        assertThat(u.output).isEqualTo(120);
    }

    @Test
    void preservesReasoningContentForNonStreamAndStream() {
        JsonNode nonStream = json.readTree("""
                {
                  "id": "ds-1",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "reasoning_content": "Step 1: factorize",
                      "content": "Answer is 42"
                    },
                    "finish_reason": "stop"
                  }],
                  "usage": {
                    "prompt_tokens": 100,
                    "completion_tokens": 40,
                    "prompt_cache_hit_tokens": 60,
                    "prompt_cache_miss_tokens": 40,
                    "completion_tokens_details": {"reasoning_tokens": 25}
                  }
                }""");

        CanonicalResponse ir = deepseek.decodeResponse(nonStream, "deepseek-r1");
        assertThat(ir.content()).containsExactly(
                new ContentPart.ReasoningPart("Step 1: factorize"),
                new ContentPart.TextPart("Answer is 42"));
        assertThat(ir.usage().cacheReadTokens()).isEqualTo(60);
        assertThat(ir.usage().inputTokens()).isEqualTo(40);
        assertThat(ir.usage().reasoningTokens()).isEqualTo(25);

        ObjectNode openaiOut = openai.encodeResponse(ir);
        assertThat(openaiOut.path("choices").get(0).path("message").path("reasoning_content").asString())
                .isEqualTo("Step 1: factorize");
        assertThat(openaiOut.path("choices").get(0).path("message").path("content").asString())
                .isEqualTo("Answer is 42");

        ObjectNode anthropicOut = anthropic.encodeResponse(ir);
        assertThat(anthropicOut.path("content").get(0).path("type").asString()).isEqualTo("thinking");
        assertThat(anthropicOut.path("content").get(0).path("thinking").asString()).isEqualTo("Step 1: factorize");
        assertThat(anthropicOut.path("content").get(1).path("text").asString()).isEqualTo("Answer is 42");

        StreamDecoder decoder = deepseek.newStreamDecoder("deepseek-r1");
        List<CanonicalStreamEvent> events = new ArrayList<>();
        events.addAll(decoder.decode(json.readTree("""
                {"id":"ds-2","choices":[{"index":0,"delta":{"reasoning_content":"Thinking..."}}]}""")));
        events.addAll(decoder.decode(json.readTree("""
                {"id":"ds-2","choices":[{"index":0,"delta":{"content":"Done"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":50,"completion_tokens":10,"prompt_cache_hit_tokens":30,"prompt_cache_miss_tokens":20}}""")));
        events.addAll(decoder.finish());

        StreamEncoder oaEnc = openai.newStreamEncoder("deepseek-r1");
        StringBuilder sse = new StringBuilder();
        events.forEach(e -> oaEnc.encode(e).forEach(sse::append));
        oaEnc.finish().forEach(sse::append);
        assertThat(sse.toString())
                .contains("\"reasoning_content\":\"Thinking...\"")
                .contains("\"content\":\"Done\"")
                .contains("\"cached_tokens\":30")
                .contains("data: [DONE]");
    }
}
