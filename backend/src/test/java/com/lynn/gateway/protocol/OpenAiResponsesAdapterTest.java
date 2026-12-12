package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalToolChoice;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.protocol.ir.StreamDecoder;
import com.lynn.gateway.protocol.ir.StreamEncoder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class OpenAiResponsesAdapterTest {
    private final OpenAiResponsesAdapter responses = new OpenAiResponsesAdapter();
    private final OpenAiChatAdapter openaiChat = new OpenAiChatAdapter();
    private final AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
    private final GeminiGenerateContentAdapter gemini = new GeminiGenerateContentAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    private ObjectNode body(String s) {
        return (ObjectNode) json.readTree(s);
    }

    @Test
    void decodesAndEncodesStringInputInstructionsFlatToolsAndReasoning() {
        ObjectNode req = body("""
                {
                  "model": "gpt-4.1",
                  "instructions": "Be concise and accurate.",
                  "input": "What is the weather in Tokyo?",
                  "tools": [
                    {
                      "type": "function",
                      "name": "get_weather",
                      "description": "Lookup city weather",
                      "parameters": {
                        "type": "object",
                        "properties": {"city": {"type": "string"}},
                        "required": ["city"]
                      }
                    }
                  ],
                  "tool_choice": {"type": "function", "name": "get_weather"},
                  "max_output_tokens": 512,
                  "temperature": 0.3,
                  "top_p": 0.9,
                  "reasoning": {"effort": "high", "summary": "concise"}
                }""");

        CanonicalRequest ir = responses.decodeRequest(req, "gpt-4.1-upstream", false);
        assertThat(ir.model()).isEqualTo("gpt-4.1-upstream");
        assertThat(ir.joinedSystemText()).isEqualTo("Be concise and accurate.");
        assertThat(ir.messages()).hasSize(1);
        assertThat(ir.messages().getFirst().role()).isEqualTo(CanonicalMessage.Role.USER);
        assertThat(ir.messages().getFirst().joinedText()).isEqualTo("What is the weather in Tokyo?");
        assertThat(ir.tools()).hasSize(1);
        assertThat(ir.tools().getFirst().name()).isEqualTo("get_weather");
        assertThat(ir.tools().getFirst().description()).isEqualTo("Lookup city weather");
        assertThat(ir.toolChoice()).isEqualTo(CanonicalToolChoice.specific("get_weather"));
        assertThat(ir.maxTokens()).isEqualTo(512);
        assertThat(ir.temperature()).isEqualTo(0.3);
        assertThat(ir.topP()).isEqualTo(0.9);
        assertThat(ir.extraParams().get("reasoning").path("effort").asString()).isEqualTo("high");

        // 编码回 Responses 格式：保持扁平 tools、扁平 tool_choice、instructions、max_output_tokens 与 reasoning
        ObjectNode encodedResponses = responses.encodeRequest(ir);
        assertThat(encodedResponses.path("model").asString()).isEqualTo("gpt-4.1-upstream");
        assertThat(encodedResponses.path("instructions").asString()).isEqualTo("Be concise and accurate.");
        assertThat(encodedResponses.path("max_output_tokens").asInt()).isEqualTo(512);
        assertThat(encodedResponses.path("tools").get(0).path("type").asString()).isEqualTo("function");
        assertThat(encodedResponses.path("tools").get(0).path("name").asString()).isEqualTo("get_weather");
        assertThat(encodedResponses.path("tools").get(0).has("function")).isFalse();
        assertThat(encodedResponses.path("tool_choice").path("type").asString()).isEqualTo("function");
        assertThat(encodedResponses.path("tool_choice").path("name").asString()).isEqualTo("get_weather");
        assertThat(encodedResponses.path("reasoning").path("effort").asString()).isEqualTo("high");
        assertThat(encodedResponses.path("reasoning").path("summary").asString()).isEqualTo("concise");

        // 跨协议编码到 OpenAI Chat Completions：转为嵌套 function 工具，并将 reasoning.effort 转为 reasoning_effort 且不泄漏 reasoning 对象
        ObjectNode encodedChat = openaiChat.encodeRequest(ir);
        assertThat(encodedChat.path("tools").get(0).path("function").path("name").asString()).isEqualTo("get_weather");
        assertThat(encodedChat.path("tool_choice").path("function").path("name").asString()).isEqualTo("get_weather");
        assertThat(encodedChat.has("reasoning")).isFalse();
        assertThat(encodedChat.path("reasoning_effort").asString()).isEqualTo("high");
    }

    @Test
    void decodesStructuredInputArrayWithRolesMultimodalFunctionCallAndOutput() {
        ObjectNode req = body("""
                {
                  "model": "gpt-4.1",
                  "input": [
                    {"type": "message", "role": "developer", "content": "Follow JSON rules."},
                    {"type": "message", "role": "user", "content": [
                      {"type": "input_text", "text": "Inspect this image"},
                      {"type": "input_image", "image_url": "data:image/png;base64,iVBORw0KGgo="}
                    ]},
                    {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "Calling tool..."}]},
                    {"type": "function_call", "call_id": "call_abc", "name": "get_weather", "arguments": "{\\"city\\":\\"Shanghai\\"}"},
                    {"type": "function_call_output", "call_id": "call_abc", "output": "{\\"temp\\":24}"}
                  ]
                }""");

        CanonicalRequest ir = responses.decodeRequest(req, "gpt-4.1", false);
        assertThat(ir.joinedSystemText()).isEqualTo("Follow JSON rules.");
        // user + coalesced assistant(text + tool_call) + tool result
        assertThat(ir.messages()).hasSize(3);
        assertThat(ir.messages().get(0).role()).isEqualTo(CanonicalMessage.Role.USER);
        assertThat(ir.messages().get(0).parts()).containsExactly(
                new ContentPart.TextPart("Inspect this image"),
                new ContentPart.ImagePart("image/png", "iVBORw0KGgo=", null));
        assertThat(ir.messages().get(1).role()).isEqualTo(CanonicalMessage.Role.ASSISTANT);
        assertThat(ir.messages().get(1).parts()).hasSize(2);
        assertThat(ir.messages().get(1).parts().get(0)).isEqualTo(new ContentPart.TextPart("Calling tool..."));
        assertThat(ir.messages().get(1).parts().get(1)).isInstanceOf(ContentPart.ToolCallPart.class);
        assertThat(ir.messages().get(2).role()).isEqualTo(CanonicalMessage.Role.TOOL);
        ContentPart.ToolResultPart tr = (ContentPart.ToolResultPart) ir.messages().get(2).parts().getFirst();
        assertThat(tr.toolCallId()).isEqualTo("call_abc");
        assertThat(tr.content()).isEqualTo("{\"temp\":24}");

        // 编码回 Responses input 数组：正确输出 input_text / input_image / assistant message / function_call / function_call_output
        ObjectNode encoded = responses.encodeRequest(ir);
        assertThat(encoded.path("instructions").asString()).isEqualTo("Follow JSON rules.");
        JsonNode input = encoded.path("input");
        assertThat(input).hasSize(4);
        assertThat(input.get(0).path("content").get(0).path("type").asString()).isEqualTo("input_text");
        assertThat(input.get(0).path("content").get(1).path("type").asString()).isEqualTo("input_image");
        assertThat(input.get(0).path("content").get(1).path("image_url").asString())
                .isEqualTo("data:image/png;base64,iVBORw0KGgo=");
        assertThat(input.get(1).path("role").asString()).isEqualTo("assistant");
        assertThat(input.get(2).path("type").asString()).isEqualTo("function_call");
        assertThat(input.get(2).path("call_id").asString()).isEqualTo("call_abc");
        assertThat(input.get(3).path("type").asString()).isEqualTo("function_call_output");
        assertThat(input.get(3).path("call_id").asString()).isEqualTo("call_abc");
        assertThat(input.get(3).path("output").asString()).isEqualTo("{\"temp\":24}");

        // 也能透明路由到 Gemini（toolCallId → toolName 反查生效）与 Anthropic
        ObjectNode encodedGemini = gemini.encodeRequest(ir);
        assertThat(encodedGemini.path("contents").get(2).path("parts").get(0).path("functionResponse").path("name").asString())
                .isEqualTo("get_weather");
        ObjectNode encodedAnthropic = anthropic.encodeRequest(ir);
        assertThat(encodedAnthropic.path("system").asString()).isEqualTo("Follow JSON rules.");
        assertThat(encodedAnthropic.path("messages").get(2).path("content").get(0).path("type").asString())
                .isEqualTo("tool_result");
    }

    @Test
    void decodesAndEncodesNonStreamResponseWithReasoningToolCallAndCachedUsage() {
        JsonNode resp = json.readTree("""
                {
                  "id": "resp_001",
                  "object": "response",
                  "status": "completed",
                  "model": "o3",
                  "output": [
                    {
                      "id": "rs_1",
                      "type": "reasoning",
                      "summary": [{"type": "summary_text", "text": "Need to check weather"}]
                    },
                    {
                      "id": "msg_1",
                      "type": "message",
                      "role": "assistant",
                      "status": "completed",
                      "content": [{"type": "output_text", "text": "Checking Tokyo weather.", "annotations": []}]
                    },
                    {
                      "id": "fc_1",
                      "type": "function_call",
                      "call_id": "call_99",
                      "name": "get_weather",
                      "arguments": "{\\"city\\":\\"Tokyo\\"}"
                    }
                  ],
                  "usage": {
                    "input_tokens": 1200,
                    "input_tokens_details": {"cached_tokens": 900},
                    "output_tokens": 80,
                    "output_tokens_details": {"reasoning_tokens": 35},
                    "total_tokens": 1280
                  }
                }""");

        Usage u = new Usage();
        responses.readUsage(resp, u);
        assertThat(u.input).isEqualTo(300);
        assertThat(u.cacheRead).isEqualTo(900);
        assertThat(u.cacheWrite).isEqualTo(0);
        assertThat(u.output).isEqualTo(80);

        CanonicalResponse ir = responses.decodeResponse(resp, "o3-gateway");
        assertThat(ir.id()).isEqualTo("resp_001");
        assertThat(ir.model()).isEqualTo("o3-gateway");
        assertThat(ir.stopReason()).isEqualTo(StopReason.TOOL_CALLS);
        assertThat(ir.content()).hasSize(3);
        assertThat(ir.content().get(0)).isEqualTo(new ContentPart.ReasoningPart("Need to check weather"));
        assertThat(ir.content().get(1)).isEqualTo(new ContentPart.TextPart("Checking Tokyo weather."));
        ContentPart.ToolCallPart tc = (ContentPart.ToolCallPart) ir.content().get(2);
        assertThat(tc.id()).isEqualTo("call_99");
        assertThat(tc.name()).isEqualTo("get_weather");
        assertThat(tc.arguments().path("city").asString()).isEqualTo("Tokyo");
        assertThat(ir.usage().inputTokens()).isEqualTo(300);
        assertThat(ir.usage().cacheReadTokens()).isEqualTo(900);
        assertThat(ir.usage().outputTokens()).isEqualTo(80);
        assertThat(ir.usage().reasoningTokens()).isEqualTo(35);

        // 编码回 Responses 非流式 JSON
        ObjectNode encoded = responses.encodeResponse(ir);
        assertThat(encoded.path("id").asString()).isEqualTo("resp_001");
        assertThat(encoded.path("object").asString()).isEqualTo("response");
        assertThat(encoded.path("status").asString()).isEqualTo("completed");
        assertThat(encoded.path("model").asString()).isEqualTo("o3-gateway");
        assertThat(encoded.path("output")).hasSize(3);
        assertThat(encoded.path("output").get(0).path("type").asString()).isEqualTo("reasoning");
        assertThat(encoded.path("output").get(1).path("content").get(0).path("text").asString())
                .isEqualTo("Checking Tokyo weather.");
        assertThat(encoded.path("output").get(2).path("type").asString()).isEqualTo("function_call");
        assertThat(encoded.path("output").get(2).path("call_id").asString()).isEqualTo("call_99");
        assertThat(encoded.path("usage").path("input_tokens").asLong()).isEqualTo(1200);
        assertThat(encoded.path("usage").path("input_tokens_details").path("cached_tokens").asLong()).isEqualTo(900);
        assertThat(encoded.path("usage").path("output_tokens").asLong()).isEqualTo(80);
        assertThat(encoded.path("usage").path("output_tokens_details").path("reasoning_tokens").asLong()).isEqualTo(35);
        assertThat(encoded.path("usage").path("total_tokens").asLong()).isEqualTo(1280);
    }

    @Test
    void decodesIncompleteResponseAndMapsStopReason() {
        JsonNode resp = json.readTree("""
                {
                  "id": "resp_inc",
                  "object": "response",
                  "status": "incomplete",
                  "incomplete_details": {"reason": "max_output_tokens"},
                  "output": [
                    {"id": "msg_1", "type": "message", "role": "assistant",
                     "content": [{"type": "output_text", "text": "truncated"}]}
                  ],
                  "usage": {"input_tokens": 20, "output_tokens": 16}
                }""");
        CanonicalResponse ir = responses.decodeResponse(resp, "gpt-4.1");
        assertThat(ir.stopReason()).isEqualTo(StopReason.LENGTH);

        ObjectNode reencoded = responses.encodeResponse(ir);
        assertThat(reencoded.path("status").asString()).isEqualTo("incomplete");
        assertThat(reencoded.path("incomplete_details").path("reason").asString()).isEqualTo("max_output_tokens");
    }

    @Test
    void streamDecoderAndEncoderHandleFullResponsesSseLifecycleIncludingToolsReasoningAndUsage() {
        List<JsonNode> sseEvents = List.of(
                json.readTree("""
                        {"type":"response.created","response":{"id":"resp_stream_1","status":"in_progress","usage":null}}"""),
                json.readTree("""
                        {"type":"response.in_progress","response":{"id":"resp_stream_1","status":"in_progress","usage":null}}"""),
                json.readTree("""
                        {"type":"response.reasoning_summary_text.delta","item_id":"rs_1","output_index":0,"summary_index":0,"delta":"Step 1"}"""),
                json.readTree("""
                        {"type":"response.output_item.added","output_index":1,"item":{"id":"msg_1","type":"message","role":"assistant","content":[]}}"""),
                json.readTree("""
                        {"type":"response.content_part.added","item_id":"msg_1","output_index":1,"content_index":0,"part":{"type":"output_text","text":""}}"""),
                json.readTree("""
                        {"type":"response.output_text.delta","item_id":"msg_1","output_index":1,"content_index":0,"delta":"Hello "}"""),
                json.readTree("""
                        {"type":"response.output_text.delta","item_id":"msg_1","output_index":1,"content_index":0,"delta":"world"}"""),
                json.readTree("""
                        {"type":"response.output_text.done","item_id":"msg_1","output_index":1,"content_index":0,"text":"Hello world"}"""),
                json.readTree("""
                        {"type":"response.output_item.added","output_index":2,"item":{"id":"fc_1","type":"function_call","call_id":"call_42","name":"get_weather","arguments":""}}"""),
                json.readTree("""
                        {"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":2,"delta":"{\\"city\\":"}"""),
                json.readTree("""
                        {"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":2,"delta":"\\"Paris\\"}"}"""),
                json.readTree("""
                        {"type":"response.function_call_arguments.done","item_id":"fc_1","output_index":2,"arguments":"{\\"city\\":\\"Paris\\"}"}"""),
                json.readTree("""
                        {"type":"response.output_item.done","output_index":2,"item":{"id":"fc_1","type":"function_call","call_id":"call_42","name":"get_weather","arguments":"{\\"city\\":\\"Paris\\"}"}}"""),
                json.readTree("""
                        {"type":"response.completed","response":{"id":"resp_stream_1","status":"completed","usage":{"input_tokens":500,"input_tokens_details":{"cached_tokens":350},"output_tokens":45,"output_tokens_details":{"reasoning_tokens":15},"total_tokens":545}}}""")
        );

        // 1. 验证直通 readUsage：忽略 created 里的 usage:null，仅提取 completed 里的完整用量
        Usage passthroughUsage = new Usage();
        sseEvents.forEach(ev -> responses.readUsage(ev, passthroughUsage));
        assertThat(passthroughUsage.input).isEqualTo(150);
        assertThat(passthroughUsage.cacheRead).isEqualTo(350);
        assertThat(passthroughUsage.output).isEqualTo(45);

        // 2. 解码为统一流事件
        StreamDecoder decoder = responses.newStreamDecoder("gpt-4.1");
        List<CanonicalStreamEvent> events = new ArrayList<>();
        sseEvents.forEach(ev -> events.addAll(decoder.decode(ev)));
        events.addAll(decoder.finish());

        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageStart ms && "resp_stream_1".equals(ms.id()));
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ReasoningDelta(String text) && "Step 1".equals(text));
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "Hello ".equals(text));
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.TextDelta(String text) && "world".equals(text));
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.ToolCallStart tc && "call_42".equals(tc.id()) && "get_weather".equals(tc.name()));
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.UsageDelta(var usage)
                && usage.inputTokens() == 150 && usage.cacheReadTokens() == 350 && usage.reasoningTokens() == 15);
        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageEnd(var stopReason) && stopReason == StopReason.TOOL_CALLS);

        // 3. 编码为标准 Responses SSE 事件流
        StreamEncoder respEncoder = responses.newStreamEncoder("gpt-4.1");
        StringBuilder respSse = new StringBuilder();
        events.forEach(e -> respEncoder.encode(e).forEach(respSse::append));
        respEncoder.finish().forEach(respSse::append);

        String sseText = respSse.toString();
        assertThat(sseText)
                .contains("event: response.created")
                .contains("event: response.in_progress")
                .contains("event: response.output_item.added")
                .contains("event: response.reasoning_summary_text.delta")
                .contains("event: response.content_part.added")
                .contains("event: response.output_text.delta")
                .contains("event: response.output_text.done")
                .contains("event: response.function_call_arguments.delta")
                .contains("event: response.function_call_arguments.done")
                .contains("event: response.output_item.done")
                .contains("event: response.completed")
                .contains("\"cached_tokens\":350")
                .contains("\"reasoning_tokens\":15")
                .contains("\"call_id\":\"call_42\"");

        // 4. 跨协议编码到 OpenAI Chat Completions SSE 与 Anthropic Messages SSE
        StreamEncoder chatEncoder = openaiChat.newStreamEncoder("gpt-4.1");
        StringBuilder chatSse = new StringBuilder();
        events.forEach(e -> chatEncoder.encode(e).forEach(chatSse::append));
        chatEncoder.finish().forEach(chatSse::append);
        assertThat(chatSse.toString())
                .contains("\"reasoning_content\":\"Step 1\"")
                .contains("\"content\":\"Hello \"")
                .contains("\"name\":\"get_weather\"")
                .contains("\"finish_reason\":\"tool_calls\"")
                .contains("\"cached_tokens\":350")
                .contains("data: [DONE]");

        StreamEncoder anEncoder = anthropic.newStreamEncoder("gpt-4.1");
        StringBuilder anSse = new StringBuilder();
        events.forEach(e -> anEncoder.encode(e).forEach(anSse::append));
        anEncoder.finish().forEach(anSse::append);
        assertThat(anSse.toString())
                .contains("event: message_start")
                .contains("\"type\":\"thinking_delta\",\"thinking\":\"Step 1\"")
                .contains("\"type\":\"text_delta\",\"text\":\"Hello \"")
                .contains("\"type\":\"tool_use\"")
                .contains("\"stop_reason\":\"tool_use\"")
                .contains("event: message_stop");
    }

    @Test
    void streamDecoderHandlesResponseFailedEvent() {
        StreamDecoder decoder = responses.newStreamDecoder("gpt-4.1");
        List<CanonicalStreamEvent> events = new ArrayList<>();
        events.addAll(decoder.decode(json.readTree("""
                {"type":"response.created","response":{"id":"resp_fail","status":"in_progress"}}""")));
        events.addAll(decoder.decode(json.readTree("""
                {"type":"response.failed","response":{"id":"resp_fail","status":"failed","error":{"code":"server_error","message":"boom"}}}""")));
        events.addAll(decoder.finish());

        assertThat(events).anyMatch(e -> e instanceof CanonicalStreamEvent.MessageEnd(var stopReason) && stopReason == StopReason.OTHER);
    }

    @Test
    void conversationPrefixIsStableAcrossMultiTurnInputArrays() {
        String turn1 = responses.conversationPrefix(body("""
                {"instructions":"You are helpful.","input":[{"role":"developer","content":"Be brief"},{"role":"user","content":"q1"}]}"""));
        String turn2 = responses.conversationPrefix(body("""
                {"instructions":"You are helpful.","input":[{"role":"developer","content":"Be brief"},{"role":"user","content":"q1"},
                 {"role":"assistant","content":"a1"},{"role":"user","content":"q2"}]}"""));
        assertThat(turn2).isEqualTo(turn1);
    }
}
