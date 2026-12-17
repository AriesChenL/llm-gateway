package com.lynn.gateway.relay;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.ContentPart;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

class FallbackRequestSanitizerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void firstPrimaryAttemptIsZeroLossUntouched() {
        ObjectNode body = (ObjectNode) JSON.readTree("""
                {
                  "model": "claude-opus-4-5",
                  "thinking": {"type": "enabled", "budget_tokens": 2048},
                  "messages": [{
                    "role": "assistant",
                    "content": [
                      {"type": "thinking", "thinking": "secret", "signature": "sig-123"},
                      {"type": "text", "text": "hello"}
                    ]
                  }]
                }""");
        var res = FallbackRequestSanitizer.sanitizePassthroughBody(Protocol.ANTHROPIC, body, false, false);
        assertThat(res.modified()).isFalse();
        assertThat(res.body()).isSameAs(body);
    }

    @Test
    void anthropicSanitizerStripsThinkingSignaturesRedactedThinkingAndUnsafeBetas() {
        ObjectNode body = (ObjectNode) JSON.readTree("""
                {
                  "model": "claude-sonnet-4-5",
                  "thinking": {"type": "enabled", "budget_tokens": 2048},
                  "output_config": {"effort": "high"},
                  "messages": [
                    {
                      "role": "assistant",
                      "content": [
                        {"type": "thinking", "thinking": "step 1", "signature": "sig-abc"},
                        {"type": "redacted_thinking", "data": "opaque"},
                        {"type": "tool_use", "id": "toolu_1", "name": "search", "input": {"q": "a"}}
                      ]
                    },
                    {
                      "role": "assistant",
                      "content": [
                        {"type": "thinking", "thinking": "only thinking", "signature": "sig-xyz"}
                      ]
                    }
                  ]
                }""");

        var res = FallbackRequestSanitizer.sanitizePassthroughBody(Protocol.ANTHROPIC, body, true, true);
        assertThat(res.modified()).isTrue();
        assertThat(res.body().has("thinking")).isFalse();
        assertThat(res.body().has("output_config")).isFalse();
        // 第一条 assistant 只保留 tool_use
        assertThat(res.body().at("/messages/0/content")).hasSize(1);
        assertThat(res.body().at("/messages/0/content/0/type").asString()).isEqualTo("tool_use");
        // 第二条原本只有 thinking 的消息不会变成非法空数组
        assertThat(res.body().at("/messages/1/content")).hasSize(1);
        assertThat(res.body().at("/messages/1/content/0/type").asString()).isEqualTo("text");
        // 原始入参未被修改
        assertThat(body.has("thinking")).isTrue();
        assertThat(body.at("/messages/0/content")).hasSize(3);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("anthropic-beta", "interleaved-thinking-2025-05-14, prompt-caching-2024-07-31, context-1m-2025-08-07");
        HttpServletRequest sanitizedReq = FallbackRequestSanitizer.sanitizeClientRequest(Protocol.ANTHROPIC, req, true, false);
        assertThat(sanitizedReq.getHeader("anthropic-beta")).isEqualTo("prompt-caching-2024-07-31");
    }

    @Test
    void responsesSanitizerStripsPreviousResponseIdReasoningItemsAndEncryptedInclude() {
        ObjectNode body = (ObjectNode) JSON.readTree("""
                {
                  "model": "gpt-5-mini",
                  "previous_response_id": "resp_12345",
                  "reasoning": {"effort": "high", "summary": "auto"},
                  "store": true,
                  "include": ["reasoning.encrypted_content", "message.output_text.logprobs"],
                  "input": [
                    {"id": "rs_1", "type": "reasoning", "encrypted_content": "enc_blob"},
                    {"id": "msg_1", "type": "message", "role": "user", "content": "hi"},
                    {"id": "fc_1", "type": "function_call", "call_id": "call_1", "name": "f", "arguments": "{}"}
                  ]
                }""");

        var res = FallbackRequestSanitizer.sanitizePassthroughBody(Protocol.OPENAI_RESPONSES, body, true, true);
        ObjectNode out = res.body();
        assertThat(out.has("previous_response_id")).isFalse();
        assertThat(out.has("reasoning")).isFalse();
        assertThat(out.has("store")).isFalse();
        assertThat(out.path("include")).hasSize(1);
        assertThat(out.at("/include/0").asString()).isEqualTo("message.output_text.logprobs");
        assertThat(out.path("input")).hasSize(2);
        assertThat(out.at("/input/0/id").isMissingNode()).isTrue();
        assertThat(out.at("/input/1/id").isMissingNode()).isTrue();
        assertThat(out.at("/input/1/call_id").asString()).isEqualTo("call_1");
    }

    @Test
    void openAiChatSanitizerStripsThoughtSignaturesAndNormalizesMaxCompletionTokens() {
        ObjectNode body = (ObjectNode) JSON.readTree("""
                {
                  "model": "gpt-4o",
                  "reasoning_effort": "high",
                  "max_completion_tokens": 1024,
                  "thinking": {"type": "enabled"},
                  "messages": [
                    {
                      "role": "assistant",
                      "reasoning_content": "old chain of thought",
                      "thought_signature": "gem-sig-1",
                      "content": [{"type": "text", "text": "ok", "cache_control": {"type": "ephemeral"}}],
                      "tool_calls": [{
                        "id": "call_1",
                        "type": "function",
                        "thought_signature": "gem-sig-2",
                        "extra_content": {"google": {"thought_signature": "gem-sig-3"}},
                        "function": {"name": "get_weather", "arguments": "{}"}
                      }]
                    }
                  ]
                }""");

        var res = FallbackRequestSanitizer.sanitizePassthroughBody(Protocol.OPENAI, body, true, true);
        ObjectNode out = res.body();
        assertThat(out.has("reasoning_effort")).isFalse();
        assertThat(out.has("thinking")).isFalse();
        assertThat(out.has("max_completion_tokens")).isFalse();
        assertThat(out.path("max_tokens").asInt()).isEqualTo(1024);
        JsonNode msg = out.at("/messages/0");
        assertThat(msg.has("reasoning_content")).isFalse();
        assertThat(msg.has("thought_signature")).isFalse();
        assertThat(msg.at("/content/0").has("cache_control")).isFalse();
        JsonNode tc = msg.at("/tool_calls/0");
        assertThat(tc.has("thought_signature")).isFalse();
        assertThat(tc.has("extra_content")).isFalse();
    }

    @Test
    void canonicalSanitizerStripsReasoningFiltersExtraParamsAndShortensLongToolIdsConsistently() {
        String longId = "toolu_01VeryLongCustomToolCallIdentifierExceedingOpenAiFortyCharLimit_9999";
        CanonicalRequest req = new CanonicalRequest(
                "gpt-5",
                false,
                List.of(),
                List.of(
                        new CanonicalMessage(CanonicalMessage.Role.ASSISTANT, List.of(
                                new ContentPart.ReasoningPart("hidden thought"),
                                new ContentPart.ToolCallPart(longId, "lookup", JsonNodeFactory.instance.objectNode()))),
                        new CanonicalMessage(CanonicalMessage.Role.TOOL, List.of(
                                new ContentPart.ToolResultPart(longId, "lookup", "result", false)))),
                List.of(),
                null, null, null, 512, List.of(),
                Map.of(
                        "thinking", JsonNodeFactory.instance.objectNode().put("type", "enabled"),
                        "reasoning_effort", JsonNodeFactory.instance.stringNode("high"),
                        "seed", JsonNodeFactory.instance.numberNode(42)));

        CanonicalRequest cleaned = FallbackRequestSanitizer.sanitizeCanonicalRequest(req, Protocol.OPENAI, true, true);
        assertThat(cleaned.extraParams()).containsKey("seed").doesNotContainKeys("thinking", "reasoning_effort");
        assertThat(cleaned.messages()).hasSize(2);
        assertThat(cleaned.messages().get(0).parts()).hasSize(1);
        var callPart = (ContentPart.ToolCallPart) cleaned.messages().get(0).parts().get(0);
        var resultPart = (ContentPart.ToolResultPart) cleaned.messages().get(1).parts().get(0);
        assertThat(callPart.id().length()).isLessThanOrEqualTo(40);
        assertThat(resultPart.toolCallId()).isEqualTo(callPart.id());
    }
}
