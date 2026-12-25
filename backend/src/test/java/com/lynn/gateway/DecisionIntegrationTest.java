package com.lynn.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.lynn.gateway.domain.RequestLog;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** 决策模型：同一种写法打到 Jev、Gemini Decision 与 OpenRouter，断言上游实际收到的内容、返回与计费。 */
class DecisionIntegrationTest extends RelayTestSupport {
    static final String QUESTIONS = """
            "questions":{
              "spam":{"type":"noul","instructions":"Is it spam?","criteria":{"true":"ads","false":{"kind":"normal"}}},
              "team":{"type":"choice","instructions":"Who?","criteria":{"billing":"money","other":null}},
              "urgency":{"type":"score","instructions":["How","urgent?"],"criteria":["low","high"]}}""";
    static final String JEV = """
            {"model":"jev-1.16.0","answers":{"spam":{"type":"noul","noul":0.9}},"usage":{"input_tokens":1000000,"output_tokens":70}}""";

    HttpResponse<String> decide(String path, String body, String... headers) throws Exception {
        String[] all = new String[headers.length + 2];
        all[0] = "Authorization";
        all[1] = "Bearer " + KEY;
        System.arraycopy(headers, 0, all, 2, headers.length);
        return post(path, body, all);
    }

    @Test
    void jev_isForwardedUntouchedAndBilledOnInput() throws Exception {
        price("jev", "0.042", "0", "0", "0");
        Upstream u = jsonUpstream(200, JEV);
        long channelId = channel("typesafe", u, "ts-key", "jev", Map.of("jev", "jev-1.16.0"), 0);

        // TypeSafe SDK 固定请求 /v1/systemone，图片能力靠请求头开启
        HttpResponse<String> r = decide("/v1/systemone", "{\"model\":\"jev\",\"state\":{\"m\":\"hi\"}," + QUESTIONS + "}",
                "TypeSafe-Danger-Zone-Images", "true");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json.readTree(r.body()).at("/answers/spam/noul").asDouble()).isEqualTo(0.9);
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/systemone").containsEntry("authorization", "Bearer ts-key")
                .containsEntry("typesafe-danger-zone-images", "true");
        JsonNode sent = json.readTree(u.bodies.getLast());
        assertThat(sent.path("model").asString()).isEqualTo("jev-1.16.0");
        assertThat(sent.at("/questions/spam/criteria/true").asString()).isEqualTo("ads");

        RequestLog log = log(r);
        assertThat(log.protocol()).isEqualTo("decisions");
        assertThat(log.messageCount()).isEqualTo(3);
        assertThat(log.cost()).isEqualByComparingTo("0.042");

        // 后台「测试渠道」自动改用决策接口
        assertThat(admin("POST", "/admin/channels/" + channelId + "/test", "{}").body()).contains("\"ok\":true");
        assertThat(u.headers.getLast()).containsEntry("path", "/v1/systemone");
    }

    @Test
    void jev_rejectsChatWithAClearMessage() throws Exception {
        Upstream u = jsonUpstream(200, JEV);
        channel("typesafe", u, "k", "gpt-x", Map.of(), 0);
        HttpResponse<String> r = chat("hi");
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("supports chat");
        assertThat(u.bodies).isEmpty();
    }

    @Test
    void jev_errorDetailReachesTheCaller() throws Exception {
        Upstream u = jsonUpstream(422, "{\"detail\":[{\"loc\":[\"body\",\"state\"],\"msg\":\"Field required\"}]}");
        channel("typesafe", u, "k", "gpt-x", Map.of(), 0);
        HttpResponse<String> r = decide("/v1/decisions", "{\"model\":\"gpt-x\"," + QUESTIONS + "}");
        assertThat(r.statusCode()).isEqualTo(422);
        assertThat(json.readTree(r.body()).at("/error/message").asString()).contains("Field required");
    }

    @Test
    void geminiDecision_translatesRequestAndResponse() throws Exception {
        price("gd", "0.1", "0", "0", "0");
        Upstream u = jsonUpstream(200, """
                {"answers":{"spam":{"type":"noul","noul":0.99,"confidence":0.99}},"usage":{"total_input_tokens":100,"total_output_tokens":0,"total_tokens":100}}""");
        channel("gemini", u, "k", "gd", Map.of("gd", "gemini-decision-2"), 0);
        HttpResponse<String> r = decide("/v1/decisions", "{\"model\":\"gd\",\"session_id\":\"s\",\"state\":{\"photo\":\"door.png\"},"
                + "\"assets\":{\"door.png\":{\"type\":\"image\",\"format\":\"png\",\"data_base64\":\"QUJD\"}}," + QUESTIONS + "}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(u.headers.getLast()).containsEntry("path", "/v1beta/decisions");

        JsonNode sent = json.readTree(u.bodies.getLast());
        assertThat(sent.propertyNames()).containsExactlyInAnyOrder("model", "input", "questions");
        assertThat(sent.at("/input/0/text").asString()).isEqualTo("{\"photo\":\"door.png\"}");
        assertThat(sent.at("/input/1/text").asString()).contains("door.png");
        assertThat(sent.at("/input/2/mime_type").asString()).isEqualTo("image/png");
        assertThat(sent.at("/questions/spam/criteria/true_description").asString()).isEqualTo("ads");
        assertThat(sent.at("/questions/spam/criteria/false_description").asString()).isEqualTo("{\"kind\":\"normal\"}");
        assertThat(sent.at("/questions/team/criteria/other").asString("?")).isEmpty();
        assertThat(sent.at("/questions/urgency/instructions").isString()).isTrue();
        assertThat(sent.at("/questions/urgency/criteria")).hasSize(2);

        JsonNode out = json.readTree(r.body());
        assertThat(out.path("model").asString()).isEqualTo("gd");
        assertThat(out.at("/answers/spam/noul").asDouble()).isEqualTo(0.99);
        assertThat(out.at("/usage/input_tokens").asInt()).isEqualTo(100);
        assertThat(log(r).inputTokens()).isEqualTo(100);

        // Gemini 不支持的问题类型明确报错，不发出去
        HttpResponse<String> box = decide("/v1/decisions",
                "{\"model\":\"gd\",\"state\":\"x\",\"questions\":{\"where\":{\"type\":\"box\",\"instructions\":\"door\"}}}");
        assertThat(box.statusCode()).isEqualTo(400);
        assertThat(box.body()).contains("where").contains("box");
        assertThat(u.bodies).hasSize(1);
    }

    @Test
    void jevFailure_fallsBackToOpenRouter() throws Exception {
        Upstream down = jsonUpstream(529, "{\"detail\":\"overloaded\"}");
        Upstream router = jsonUpstream(200, JEV);
        channel("typesafe", down, "k", "gpt-x", Map.of(), 10);
        channel("openrouter", router, "k", "gpt-x", Map.of("gpt-x", "typesafe/jev-1.16"), 0);
        HttpResponse<String> r = decide("/v1/decisions", "{\"model\":\"gpt-x\",\"state\":\"x\"," + QUESTIONS + "}");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(down.bodies).hasSize(1);
        assertThat(router.headers.getLast()).containsEntry("path", "/v1/decisions");
        assertThat(json.readTree(router.bodies.getLast()).path("model").asString()).isEqualTo("typesafe/jev-1.16");
    }

    @Test
    void emptyQuestions_areRejected() throws Exception {
        assertThat(decide("/v1/decisions", "{\"model\":\"gpt-x\",\"state\":\"x\",\"questions\":{}}").statusCode()).isEqualTo(400);
    }
}
