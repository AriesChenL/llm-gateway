package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class AnthropicMessagesAdapterTest {
    private final AnthropicMessagesAdapter adapter = new AnthropicMessagesAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void streamUsageIsCumulativeAcrossStartAndDelta() {
        Usage u = new Usage();
        adapter.readUsage(json.readTree("""
                {"type":"message_start","message":{"usage":{"input_tokens":5,"cache_creation_input_tokens":100,
                 "cache_read_input_tokens":900,"output_tokens":1}}}"""), u);
        adapter.readUsage(json.readTree("{\"type\":\"message_delta\",\"usage\":{\"output_tokens\":42}}"), u);
        assertThat(u.input).isEqualTo(5);
        assertThat(u.cacheWrite).isEqualTo(100);
        assertThat(u.cacheRead).isEqualTo(900);
        // message_delta 只给了 output_tokens，其他字段保留 message_start 的值
        assertThat(u.output).isEqualTo(42);
    }

    @Test
    void nonStreamUsageIsReadFromTopLevel() {
        Usage u = new Usage();
        adapter.readUsage(json.readTree("{\"usage\":{\"input_tokens\":7,\"output_tokens\":3}}"), u);
        assertThat(u.input).isEqualTo(7);
        assertThat(u.output).isEqualTo(3);
    }

    @Test
    void conversationPrefixUsesSystemAndFirstMessage() {
        ObjectNode turn1 = (ObjectNode) json.readTree("""
                {"system":"s","messages":[{"role":"user","content":"q1"}]}""");
        ObjectNode turn2 = (ObjectNode) json.readTree("""
                {"system":"s","messages":[{"role":"user","content":"q1"},{"role":"assistant","content":"a"},
                                          {"role":"user","content":"q2"}]}""");
        assertThat(adapter.conversationPrefix(turn2)).isEqualTo(adapter.conversationPrefix(turn1));
    }

    @Test
    void errorBodyFollowsAnthropicShape() {
        var node = json.readTree(adapter.errorBody("overloaded_error", "busy"));
        assertThat(node.path("type").asString()).isEqualTo("error");
        assertThat(node.path("error").path("type").asString()).isEqualTo("overloaded_error");
    }
}
