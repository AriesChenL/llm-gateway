package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class OpenAiChatAdapterTest {
    private final OpenAiChatAdapter adapter = new OpenAiChatAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    private ObjectNode body(String s) {
        return (ObjectNode) json.readTree(s);
    }

    @Test
    void prepareAsksForUsageOnlyOnStreams() {
        ObjectNode stream = body("{\"stream_options\":{\"include_obfuscation\":false}}");
        adapter.prepare(stream, true);
        assertThat(stream.path("stream_options").path("include_usage").asBoolean()).isTrue();
        // 客户端自己的 stream_options 不能被覆盖掉
        assertThat(stream.path("stream_options").path("include_obfuscation").asBoolean(true)).isFalse();

        ObjectNode plain = body("{}");
        adapter.prepare(plain, false);
        assertThat(plain.has("stream_options")).isFalse();
    }

    @Test
    void readUsageSubtractsCachedTokensFromInput() {
        Usage u = new Usage();
        adapter.readUsage(json.readTree("""
                {"usage":{"prompt_tokens":1000,"completion_tokens":20,
                          "prompt_tokens_details":{"cached_tokens":700,"cache_write_tokens":100}}}"""), u);
        assertThat(u.input).isEqualTo(200);
        assertThat(u.cacheRead).isEqualTo(700);
        assertThat(u.cacheWrite).isEqualTo(100);
        assertThat(u.output).isEqualTo(20);
    }

    @Test
    void readUsageIgnoresChunksWithoutUsage() {
        Usage u = new Usage();
        u.output = 5;
        adapter.readUsage(json.readTree("{\"choices\":[],\"usage\":null}"), u);
        assertThat(u.output).isEqualTo(5);
    }

    @Test
    void conversationPrefixIsStableAcrossTurns() {
        String turn1 = adapter.conversationPrefix(body("""
                {"messages":[{"role":"system","content":"s"},{"role":"user","content":"q1"}]}"""));
        String turn2 = adapter.conversationPrefix(body("""
                {"messages":[{"role":"system","content":"s"},{"role":"user","content":"q1"},
                             {"role":"assistant","content":"a1"},{"role":"user","content":"q2"}]}"""));
        assertThat(turn2).isEqualTo(turn1);
        // 没有 system 消息时同样稳定
        assertThat(adapter.conversationPrefix(body("{\"messages\":[{\"role\":\"user\",\"content\":\"q1\"}]}")))
                .isEqualTo(adapter.conversationPrefix(body(
                        "{\"messages\":[{\"role\":\"user\",\"content\":\"q1\"},{\"role\":\"assistant\",\"content\":\"a\"}]}")));
    }

    @Test
    void errorBodyIsValidJsonEvenWithQuotes() {
        var node = json.readTree(adapter.errorBody("upstream_error", "bad \"thing\" \\ here"));
        assertThat(node.path("error").path("message").asString()).isEqualTo("bad \"thing\" \\ here");
    }

    @Test
    void decodeRequestHandlesMissingAndAlternativeMaxTokenFieldsWithoutUnboxingNpe() {
        var withoutMax = adapter.decodeRequest(
                body("{\"model\":\"gpt-4o\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
                "gpt-4o",
                false);
        assertThat(withoutMax.maxTokens()).isNull();

        var withCompletionMax = adapter.decodeRequest(
                body("{\"model\":\"gpt-4o\",\"max_completion_tokens\":256,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"),
                "gpt-4o",
                false);
        assertThat(withCompletionMax.maxTokens()).isEqualTo(256);
    }
}
