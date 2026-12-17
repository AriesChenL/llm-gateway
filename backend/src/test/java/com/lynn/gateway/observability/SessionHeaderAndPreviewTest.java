package com.lynn.gateway.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.TraceHeaderSettings;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.StopReason;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class SessionHeaderAndPreviewTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void extractsSessionIdPriorityPrefixTagsAndExtraHeadersSafely() {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Conversation-Id", "conv-fallback");
        req.addHeader("X-Session-Id", "  react-sess-42\r\n ");
        req.addHeader("X-Tag-Agent", "planner");
        req.addHeader("X-Tag-Step", "3");
        req.addHeader("X-Run-Id", "run-999");
        req.addHeader("Authorization", "Bearer sk-secret");

        TraceHeaderSettings settings = new TraceHeaderSettings(
                List.of("X-Session-Id", "X-Conversation-Id"),
                "X-Tag-",
                List.of("X-Run-Id", "Authorization"),
                true);

        SessionHeaderExtractor.Extracted extracted = SessionHeaderExtractor.extract(req, settings);
        assertThat(extracted.sessionId()).isEqualTo("react-sess-42");
        assertThat(extracted.customHeaders())
                .containsEntry("agent", "planner")
                .containsEntry("step", "3")
                .containsEntry("x-run-id", "run-999")
                .doesNotContainKey("authorization");
    }

    @Test
    void validatesCustomHeaderSettingsAndBlocksSensitiveHeaders() {
        TraceHeaderSettings normalized = SessionHeaderExtractor.validateAndNormalize(new TraceHeaderSettings(
                List.of(" X-My-Session ", "x-my-session", "X-Thread-Id"),
                " X-Meta- ",
                List.of("X-Agent-Step", "x-agent-step"),
                false));
        assertThat(normalized.sessionHeaders()).containsExactly("X-My-Session", "X-Thread-Id");
        assertThat(normalized.tagPrefix()).isEqualTo("X-Meta-");
        assertThat(normalized.extraHeaders()).containsExactly("X-Agent-Step");
        assertThat(normalized.sessionAffinityEnabled()).isFalse();

        assertThatThrownBy(() -> SessionHeaderExtractor.validateAndNormalize(new TraceHeaderSettings(
                List.of("Authorization"), "X-Tag-", List.of(), true)))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("敏感请求头");

        assertThatThrownBy(() -> SessionHeaderExtractor.validateAndNormalize(new TraceHeaderSettings(
                List.of("Invalid Header!"), "X-Tag-", List.of(), true)))
                .isInstanceOf(GatewayException.class);
    }

    @Test
    void capturesStructuredResponsePreviewForNonStreamAndStream() {
        TraceProperties props = TraceProperties.defaults();
        OpenAiChatAdapter openai = new OpenAiChatAdapter();

        byte[] rawJson = """
                {
                  "id": "chatcmpl-1",
                  "choices": [{
                    "message": {
                      "role": "assistant",
                      "reasoning_content": "Need weather tool",
                      "content": "Checking Tokyo weather...",
                      "tool_calls": [{
                        "id": "call_1",
                        "type": "function",
                        "function": {"name": "get_weather", "arguments": "{\\"city\\":\\"Tokyo\\"}"}
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }]
                }""".getBytes(StandardCharsets.UTF_8);

        String nonStreamPreview = ResponsePreviewCapture.fromRawJson(rawJson, openai, "gpt-5", props, JSON);
        assertThat(nonStreamPreview).isNotNull();
        JsonNode node = JSON.readTree(nonStreamPreview);
        assertThat(node.path("text").asString()).isEqualTo("Checking Tokyo weather...");
        assertThat(node.path("reasoning").asString()).isEqualTo("Need weather tool");
        assertThat(node.at("/toolCalls/0/name").asString()).isEqualTo("get_weather");
        assertThat(node.at("/toolCalls/0/arguments").asString()).contains("Tokyo");

        // 同协议 OpenAI SSE 流式增量采集
        ResponsePreviewCapture.StreamCollector sseCollector = ResponsePreviewCapture.newStreamCollector(props, JSON);
        sseCollector.onRawSseData("{\"choices\":[{\"delta\":{\"reasoning_content\":\"think \"}}]}");
        sseCollector.onRawSseData("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"q\\\":\\\"\"}}]}}]}");
        sseCollector.onRawSseData("{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"react\\\"}\"}}]}}]}");
        sseCollector.onRawSseData("{\"choices\":[{\"delta\":{\"content\":\"Done!\"},\"finish_reason\":\"stop\"}]}");
        JsonNode sseNode = JSON.readTree(sseCollector.finish());
        assertThat(sseNode.path("reasoning").asString()).isEqualTo("think ");
        assertThat(sseNode.path("text").asString()).isEqualTo("Done!");
        assertThat(sseNode.at("/toolCalls/0/name").asString()).isEqualTo("search");
        assertThat(sseNode.at("/toolCalls/0/arguments").asString()).isEqualTo("{\"q\":\"react\"}");

        // SDK CanonicalStreamEvent 采集
        ResponsePreviewCapture.StreamCollector sdkCollector = ResponsePreviewCapture.newStreamCollector(props, JSON);
        sdkCollector.onCanonicalEvent(new CanonicalStreamEvent.ReasoningDelta("step1"));
        sdkCollector.onCanonicalEvent(new CanonicalStreamEvent.TextDelta("final answer"));
        sdkCollector.onCanonicalEvent(new CanonicalStreamEvent.MessageEnd(StopReason.STOP));
        JsonNode sdkNode = JSON.readTree(sdkCollector.finish());
        assertThat(sdkNode.path("reasoning").asString()).isEqualTo("step1");
        assertThat(sdkNode.path("text").asString()).isEqualTo("final answer");

        // 关闭预览存储时返回 null
        TraceProperties disabled = new TraceProperties(false, 1024);
        assertThat(ResponsePreviewCapture.fromRawJson(rawJson, openai, "gpt-5", disabled, JSON)).isNull();
    }
}
