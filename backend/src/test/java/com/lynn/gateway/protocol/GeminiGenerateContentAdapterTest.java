package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import com.lynn.gateway.upstream.UpstreamClient;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class GeminiGenerateContentAdapterTest {
    private final GeminiGenerateContentAdapter gemini = new GeminiGenerateContentAdapter();
    private final OpenAiChatAdapter openai = new OpenAiChatAdapter();
    private final AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void resolvesDynamicPathsAndHeaderAuthWithoutQueryKey() {
        assertThat(gemini.id()).isEqualTo("gemini");
        assertThat(gemini.upstreamPath("gemini-2.5-pro", false))
                .isEqualTo("/v1beta/models/gemini-2.5-pro:generateContent");
        assertThat(gemini.upstreamPath("models/gemini-2.5-pro", true))
                .isEqualTo("/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse");
        assertThat(gemini.modelsPath()).isEqualTo("/v1beta/models");

        HttpRequest.Builder builder = HttpRequest.newBuilder(
                UpstreamClient.resolveUri("https://generativelanguage.googleapis.com",
                        gemini.upstreamPath("gemini-2.5-flash", false)));
        gemini.applyUpstreamHeaders(builder, "AIza-secret", null);
        HttpRequest req = builder.build();
        assertThat(req.uri()).isEqualTo(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"));
        assertThat(req.uri().getQuery()).isNull();
        assertThat(req.headers().firstValue("x-goog-api-key")).contains("AIza-secret");
        assertThat(req.headers().firstValue("Authorization")).isEmpty();
    }

    @Test
    void parsesModelIdsAndStripsModelsPrefix() {
        JsonNode list = json.readTree("""
                {
                  "models": [
                    {"name": "models/gemini-2.5-pro", "supportedGenerationMethods": ["generateContent", "countTokens"]},
                    {"name": "models/gemini-2.5-flash", "supportedGenerationMethods": ["generateContent"]},
                    {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                    {"name": "models/aqa", "supportedGenerationMethods": ["generateAnswer"]}
                  ]
                }""");
        assertThat(gemini.parseModelIds(list)).containsExactly("gemini-2.5-pro", "gemini-2.5-flash", "text-embedding-004");
    }

    @Test
    void encodesOpenAiCanonicalRequestWithSystemToolsMultimodalAndToolResults() {
        ObjectNode openaiReq = (ObjectNode) json.readTree("""
                {
                  "model": "gemini-2.5-pro",
                  "temperature": 0.4,
                  "top_p": 0.9,
                  "max_tokens": 512,
                  "stop": ["END"],
                  "messages": [
                    {"role": "system", "content": "You are concise."},
                    {"role": "user", "content": [
                      {"type": "text", "text": "What is in this image?"},
                      {"type": "image_url", "image_url": {"url": "data:image/png;base64,iVBORw0KGgo="}}
                    ]},
                    {"role": "assistant", "content": null, "tool_calls": [
                      {"id": "call_1", "type": "function", "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Shanghai\\"}"}}
                    ]},
                    {"role": "tool", "tool_call_id": "call_1", "content": "{\\"temp\\":22}"}
                  ],
                  "tools": [
                    {
                      "type": "function",
                      "function": {
                        "name": "get_weather",
                        "description": "Query weather",
                        "parameters": {
                          "$schema": "https://json-schema.org/draft/2020-12/schema",
                          "type": "object",
                          "additionalProperties": false,
                          "properties": {"city": {"type": "string"}},
                          "required": ["city"]
                        }
                      }
                    }
                  ],
                  "tool_choice": {"type": "function", "function": {"name": "get_weather"}}
                }""");

        CanonicalRequest ir = openai.decodeRequest(openaiReq, "gemini-2.5-pro", false);
        ObjectNode encoded = gemini.encodeRequest(ir);

        assertThat(encoded.path("systemInstruction").path("parts").get(0).path("text").asString())
                .isEqualTo("You are concise.");
        assertThat(encoded.path("contents")).hasSize(3);
        assertThat(encoded.path("contents").get(0).path("role").asString()).isEqualTo("user");
        assertThat(encoded.path("contents").get(0).path("parts").get(1).path("inlineData").path("mimeType").asString())
                .isEqualTo("image/png");
        assertThat(encoded.path("contents").get(1).path("role").asString()).isEqualTo("model");
        assertThat(encoded.path("contents").get(1).path("parts").get(0).path("functionCall").path("name").asString())
                .isEqualTo("get_weather");
        assertThat(encoded.path("contents").get(2).path("role").asString()).isEqualTo("user");
        assertThat(encoded.path("contents").get(2).path("parts").get(0).path("functionResponse").path("name").asString())
                .isEqualTo("get_weather");
        assertThat(encoded.path("contents").get(2).path("parts").get(0).path("functionResponse").path("response").path("temp").asInt())
                .isEqualTo(22);

        JsonNode genCfg = encoded.path("generationConfig");
        assertThat(genCfg.path("temperature").asDouble()).isEqualTo(0.4);
        assertThat(genCfg.path("topP").asDouble()).isEqualTo(0.9);
        assertThat(genCfg.path("maxOutputTokens").asInt()).isEqualTo(512);
        assertThat(genCfg.path("stopSequences").get(0).asString()).isEqualTo("END");

        JsonNode params = encoded.path("tools").get(0).path("functionDeclarations").get(0).path("parameters");
        assertThat(params.has("$schema")).isFalse();
        assertThat(params.has("additionalProperties")).isFalse();
        assertThat(params.path("properties").path("city").path("type").asString()).isEqualTo("string");
        assertThat(encoded.path("toolConfig").path("functionCallingConfig").path("mode").asString()).isEqualTo("ANY");
        assertThat(encoded.path("toolConfig").path("functionCallingConfig").path("allowedFunctionNames").get(0).asString())
                .isEqualTo("get_weather");
    }

    @Test
    void decodesNonStreamResponseWithThoughtsFunctionCallAndCachedUsage() {
        JsonNode resp = json.readTree("""
                {
                  "responseId": "resp_123",
                  "candidates": [
                    {
                      "content": {
                        "role": "model",
                        "parts": [
                          {"text": "thinking step", "thought": true},
                          {"text": "Checking weather"},
                          {"functionCall": {"name": "get_weather", "args": {"city": "Beijing"}}}
                        ]
                      },
                      "finishReason": "STOP"
                    }
                  ],
                  "usageMetadata": {
                    "promptTokenCount": 1200,
                    "candidatesTokenCount": 85,
                    "cachedContentTokenCount": 800,
                    "thoughtsTokenCount": 200,
                    "totalTokenCount": 1485
                  }
                }""");

        Usage u = new Usage();
        gemini.readUsage(resp, u);
        assertThat(u.input).isEqualTo(400);
        assertThat(u.cacheRead).isEqualTo(800);
        assertThat(u.cacheWrite).isEqualTo(0);
        assertThat(u.output).isEqualTo(285);

        CanonicalResponse canonical = gemini.decodeResponse(resp, "gemini-2.5-pro");
        assertThat(canonical.stopReason()).isEqualTo(StopReason.TOOL_CALLS);
        assertThat(canonical.content()).hasSize(3);
        assertThat(canonical.content().get(0)).isEqualTo(new ContentPart.ReasoningPart("thinking step"));
        assertThat(canonical.content().get(1)).isEqualTo(new ContentPart.TextPart("Checking weather"));
        assertThat(canonical.content().get(2)).isInstanceOf(ContentPart.ToolCallPart.class);
        assertThat(canonical.usage().reasoningTokens()).isEqualTo(200);

        ObjectNode asOpenAi = openai.encodeResponse(canonical);
        assertThat(asOpenAi.path("choices").get(0).path("finish_reason").asString()).isEqualTo("tool_calls");
        assertThat(asOpenAi.path("choices").get(0).path("message").path("reasoning_content").asString())
                .isEqualTo("thinking step");
        assertThat(asOpenAi.path("usage").path("prompt_tokens_details").path("cached_tokens").asLong()).isEqualTo(800);
        assertThat(asOpenAi.path("usage").path("completion_tokens_details").path("reasoning_tokens").asLong()).isEqualTo(200);
    }

    @Test
    void streamsGeminiChunksToBothOpenAiAndAnthropicClients() {
        List<JsonNode> chunks = List.of(
                json.readTree("""
                        {"responseId":"g1","candidates":[{"content":{"parts":[{"text":"hmm","thought":true}]}}]}"""),
                json.readTree("""
                        {"responseId":"g1","candidates":[{"content":{"parts":[{"text":"Hello "}]}}]}"""),
                json.readTree("""
                        {"responseId":"g1","candidates":[{"content":{"parts":[{"text":"world"}]},"finishReason":"STOP"}],
                         "usageMetadata":{"promptTokenCount":500,"candidatesTokenCount":12,"cachedContentTokenCount":300,"thoughtsTokenCount":8}}""")
        );

        StreamDecoder decoder = gemini.newStreamDecoder("gemini-2.5-pro");
        List<CanonicalStreamEvent> events = new ArrayList<>();
        chunks.forEach(c -> events.addAll(decoder.decode(c)));
        events.addAll(decoder.finish());

        StreamEncoder oaEncoder = openai.newStreamEncoder("gemini-2.5-pro");
        StringBuilder oaSse = new StringBuilder();
        events.forEach(e -> oaEncoder.encode(e).forEach(oaSse::append));
        oaEncoder.finish().forEach(oaSse::append);
        assertThat(oaSse.toString())
                .contains("\"reasoning_content\":\"hmm\"")
                .contains("\"content\":\"Hello \"")
                .contains("\"content\":\"world\"")
                .contains("\"finish_reason\":\"stop\"")
                .contains("\"cached_tokens\":300")
                .contains("data: [DONE]");

        StreamEncoder anEncoder = anthropic.newStreamEncoder("gemini-2.5-pro");
        StringBuilder anSse = new StringBuilder();
        events.forEach(e -> anEncoder.encode(e).forEach(anSse::append));
        anEncoder.finish().forEach(anSse::append);
        assertThat(anSse.toString())
                .contains("event: message_start")
                .contains("\"type\":\"thinking_delta\",\"thinking\":\"hmm\"")
                .contains("\"type\":\"text_delta\",\"text\":\"Hello \"")
                .contains("\"type\":\"text_delta\",\"text\":\"world\"")
                .contains("\"stop_reason\":\"end_turn\"")
                .contains("event: message_stop");
    }
}
