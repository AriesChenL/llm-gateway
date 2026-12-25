package com.lynn.gateway.protocol.endpoint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Usage;
import com.lynn.gateway.observability.TraceDiagnostics;
import com.lynn.gateway.observability.TraceProperties;
import com.lynn.gateway.protocol.GeminiGenerateContentAdapter;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.Protocol;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class EmbeddingAdaptersTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final OpenAiEmbeddingAdapter openai = new OpenAiEmbeddingAdapter();
    private final GlmEmbeddingAdapter glm = new GlmEmbeddingAdapter();
    private final GeminiEmbeddingAdapter gemini = new GeminiEmbeddingAdapter();

    @Test
    void registryMapsSupportedProtocolsAndRejectsUnsupported() {
        EndpointRegistry registry = new EndpointRegistry(List.of(openai, glm, gemini));
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.OPENAI)).contains(openai);
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.OPENAI_RESPONSES)).contains(openai);
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.DEEPSEEK)).contains(openai);
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.GLM)).contains(glm);
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.GEMINI)).contains(gemini);
        assertThat(registry.find(RelayOperation.EMBEDDING, Protocol.ANTHROPIC)).isEmpty();
    }

    @Test
    void openAiAndGlmAdaptersPreserveFieldsAndExtractUsage() {
        ObjectNode req = (ObjectNode) json.readTree("""
                {"model":"emb-alias","input":["hello","world"],"dimensions":512,"encoding_format":"float"}""");
        ObjectNode openaiOut = openai.buildRequest(req, "text-embedding-3-small");
        assertThat(openaiOut.path("model").asString()).isEqualTo("text-embedding-3-small");
        assertThat(openaiOut.path("dimensions").asInt()).isEqualTo(512);
        assertThat(openai.upstreamPath(new OpenAiChatAdapter(), "text-embedding-3-small")).isEqualTo("/v1/embeddings");
        assertThat(glm.upstreamPath(new GlmChatAdapter(), "embedding-3")).isEqualTo("/embeddings");

        Usage usage = new Usage();
        byte[] raw = """
                {"object":"list","data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],"model":"text-embedding-3-small","usage":{"prompt_tokens":18,"total_tokens":18}}"""
                .getBytes(StandardCharsets.UTF_8);
        byte[] out = openai.transformResponse(raw, req, "emb-alias", usage, json);
        assertThat(out).isEqualTo(raw);
        assertThat(usage.input).isEqualTo(18);
        assertThat(usage.output).isZero();
    }

    @Test
    void geminiAdapterTranslatesBatchRequestsFloatAndBase64Responses() throws Exception {
        ObjectNode floatReq = (ObjectNode) json.readTree("""
                {"model":"emb-gemini","input":["alpha","beta"],"dimensions":256}""");
        assertThat(gemini.upstreamPath(new GeminiGenerateContentAdapter(), "models/gemini-embedding-001"))
                .isEqualTo("/v1beta/models/gemini-embedding-001:batchEmbedContents");

        ObjectNode geminiBody = gemini.buildRequest(floatReq, "gemini-embedding-001");
        assertThat(geminiBody.path("requests")).hasSize(2);
        assertThat(geminiBody.at("/requests/0/model").asString()).isEqualTo("models/gemini-embedding-001");
        assertThat(geminiBody.at("/requests/0/content/parts/0/text").asString()).isEqualTo("alpha");
        assertThat(geminiBody.at("/requests/0/outputDimensionality").asInt()).isEqualTo(256);

        byte[] geminiRes = """
                {
                  "embeddings": [
                    {"values": [0.5, -1.25], "statistics": {"tokenCount": 4}},
                    {"values": [2.0, 0.0], "statistics": {"tokenCount": 6}}
                  ]
                }""".getBytes(StandardCharsets.UTF_8);
        Usage usage = new Usage();
        byte[] openAiBytes = gemini.transformResponse(geminiRes, floatReq, "emb-gemini", usage, json);
        JsonNode openAiNode = json.readTree(openAiBytes);
        assertThat(openAiNode.path("object").asString()).isEqualTo("list");
        assertThat(openAiNode.path("model").asString()).isEqualTo("emb-gemini");
        assertThat(openAiNode.path("data")).hasSize(2);
        assertThat(openAiNode.at("/data/0/embedding/0").asDouble()).isEqualTo(0.5);
        assertThat(openAiNode.at("/data/1/index").asInt()).isEqualTo(1);
        assertThat(openAiNode.at("/usage/prompt_tokens").asLong()).isEqualTo(10);
        assertThat(usage.input).isEqualTo(10);

        // base64 encoding_format 按 IEEE 754 little-endian float32 编码
        ObjectNode b64Req = (ObjectNode) json.readTree("""
                {"model":"emb-gemini","input":"alpha","encoding_format":"base64"}""");
        byte[] b64Bytes = gemini.transformResponse(geminiRes, b64Req, "emb-gemini", new Usage(), json);
        String encoded = json.readTree(b64Bytes).at("/data/0/embedding").asString();
        ByteBuffer decoded = ByteBuffer.wrap(Base64.getDecoder().decode(encoded)).order(ByteOrder.LITTLE_ENDIAN);
        assertThat(decoded.getFloat()).isEqualTo(0.5f);
        assertThat(decoded.getFloat()).isEqualTo(-1.25f);

        // token ID 数组在 Gemini 原生接口下返回清晰 400
        ObjectNode tokenArrayReq = (ObjectNode) json.readTree("""
                {"model":"emb-gemini","input":[101,202]}""");
        assertThatThrownBy(() -> gemini.buildRequest(tokenArrayReq, "gemini-embedding-001"))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("string");
    }

    @Test
    void embeddingTraceDiagnosticsCapsLargeBatchWithoutCopyingWholePayload() {
        TraceDiagnostics diag = new TraceDiagnostics(TraceProperties.defaults(), json);
        ObjectNode batch = json.createObjectNode().put("model", "text-embedding-3-small");
        var arr = batch.putArray("input");
        for (int i = 0; i < 20; i++) {
            arr.add("doc-" + i + "-" + "x".repeat(1200));
        }
        var snap = diag.captureEmbeddingBody(batch);
        assertThat(snap.messageCount()).isEqualTo(20);
        assertThat(snap.systemHash()).isNull();
        assertThat(snap.prefixHash()).isNull();
        assertThat(snap.requestPreview()).contains("(+12 more items)");
        assertThat(snap.requestPreview()).contains("[1206 chars]");
    }
}
