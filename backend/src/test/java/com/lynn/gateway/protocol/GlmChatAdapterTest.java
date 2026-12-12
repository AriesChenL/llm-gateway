package com.lynn.gateway.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.upstream.UpstreamClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class GlmChatAdapterTest {
    private final GlmChatAdapter glm = new GlmChatAdapter();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void resolvesBigModelV4PathsWithoutExtraV1() {
        assertThat(glm.id()).isEqualTo("glm");
        assertThat(glm.path()).isEqualTo("/chat/completions");
        assertThat(glm.modelsPath()).isEqualTo("/models");

        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/paas/v4", glm.upstreamPath("glm-4.5", false)))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/paas/v4/chat/completions"));
        assertThat(UpstreamClient.resolveUri("https://open.bigmodel.cn/api/paas/v4/", glm.modelsPath()))
                .isEqualTo(URI.create("https://open.bigmodel.cn/api/paas/v4/models"));

        // BigModel v4 不额外注入 stream_options
        ObjectNode body = (ObjectNode) json.readTree("{}");
        glm.prepare(body, true);
        assertThat(body.has("stream_options")).isFalse();
    }

    @Test
    void readsCachedUsageAndParsesZhipuErrorFormats() {
        Usage u = new Usage();
        glm.readUsage(json.readTree("""
                {"usage":{"prompt_tokens":600,"completion_tokens":80,
                          "prompt_tokens_details":{"cached_tokens":400}}}"""), u);
        assertThat(u.input).isEqualTo(200);
        assertThat(u.cacheRead).isEqualTo(400);
        assertThat(u.output).isEqualTo(80);

        String err1 = glm.extractErrorMessage("{\"error\":{\"code\":\"1234\",\"message\":\"Invalid API key\"}}"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(err1).isEqualTo("[1234] Invalid API key");

        String err2 = glm.extractErrorMessage("{\"code\":\"1211\",\"msg\":\"模型不存在\"}"
                .getBytes(StandardCharsets.UTF_8));
        assertThat(err2).isEqualTo("[1211] 模型不存在");

        String notFoundMsg = glm.formatUpstreamModelsError(404, "Not Found");
        assertThat(notFoundMsg).contains("BigModel v4").contains("/models").contains("测试");
    }
}
