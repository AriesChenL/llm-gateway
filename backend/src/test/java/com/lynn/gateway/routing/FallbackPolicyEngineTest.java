package com.lynn.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.FallbackPolicy;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import com.lynn.gateway.protocol.ir.CanonicalUsage;
import com.lynn.gateway.protocol.ir.ContentPart;
import com.lynn.gateway.protocol.ir.StopReason;
import com.lynn.gateway.relay.ResponseFallbackTriggeredException;
import com.lynn.gateway.relay.ResponseQualityInspector;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class FallbackPolicyEngineTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void validatorAcceptsMixedStepsAndRejectsInvalidConfigs() {
        Set<String> models = Set.of("claude-opus", "gpt-5", "claude-sonnet");
        Map<Long, FallbackPolicyValidator.ChannelInfo> channels = Map.of(
                1L, new FallbackPolicyValidator.ChannelInfo(1L, "ch-a", Map.of("claude-opus", "opus", "claude-sonnet", "sonnet")),
                2L, new FallbackPolicyValidator.ChannelInfo(2L, "ch-b", Map.of("gpt-5", "gpt-5")));

        FallbackPolicy valid = new FallbackPolicy(
                true,
                new FallbackPolicy.FallbackTriggers("default", List.of("client_error"), true, true, List.of(" I cannot ", "I cannot")),
                List.of(
                        new FallbackPolicy.Step("claude-opus", 1L, false, null),
                        new FallbackPolicy.Step("gpt-5", 2L, true, null),
                        new FallbackPolicy.Step("claude-sonnet", null, false, null)));

        FallbackPolicy normalized = FallbackPolicyValidator.validateAndNormalize(valid, models::contains, channels::get);
        assertThat(normalized).isNotNull();
        assertThat(normalized.active()).isTrue();
        assertThat(normalized.steps()).hasSize(3);
        assertThat(normalized.defaultTriggers().refusalKeywords()).containsExactly("I cannot");

        // 启用但无步骤拒绝
        assertThatThrownBy(() -> FallbackPolicyValidator.validateAndNormalize(
                new FallbackPolicy(true, null, List.of()), models::contains, channels::get))
                .isInstanceOf(GatewayException.class);

        // 渠道未部署该模型拒绝
        assertThatThrownBy(() -> FallbackPolicyValidator.validateAndNormalize(
                new FallbackPolicy(true, null, List.of(new FallbackPolicy.Step("gpt-5", 1L, false, null))),
                models::contains, channels::get))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("未部署模型");

        // 重复步骤拒绝
        assertThatThrownBy(() -> FallbackPolicyValidator.validateAndNormalize(
                new FallbackPolicy(true, null, List.of(
                        new FallbackPolicy.Step("claude-opus", 1L, false, null),
                        new FallbackPolicy.Step("claude-opus", 1L, true, null))),
                models::contains, channels::get))
                .isInstanceOf(GatewayException.class)
                .hasMessageContaining("重复");

        // 自定义错误模式下无任何触发条件拒绝
        assertThatThrownBy(() -> FallbackPolicyValidator.validateAndNormalize(
                new FallbackPolicy(true,
                        new FallbackPolicy.FallbackTriggers("custom", List.of(), false, false, List.of()),
                        List.of(new FallbackPolicy.Step("claude-opus", null, false, null))),
                models::contains, channels::get))
                .isInstanceOf(GatewayException.class);

        // 未启用且无步骤、默认触发条件规范化为 null
        assertThat(FallbackPolicyValidator.validateAndNormalize(
                new FallbackPolicy(false, FallbackPolicy.FallbackTriggers.defaults(), List.of()),
                models::contains, channels::get)).isNull();
    }

    @Test
    void triggerMatcherEvaluatesDefaultAndCustomModes() {
        FallbackPolicy.FallbackTriggers def = FallbackPolicy.FallbackTriggers.defaults();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnIoFailure(def, CallOutcome.Failure.TIMEOUT)).isTrue();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(def, 500, false, true)).isTrue();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(def, 400, false, false)).isFalse();

        FallbackPolicy.FallbackTriggers defWith4xx = new FallbackPolicy.FallbackTriggers(
                "default", List.of("client_error"), false, false, List.of());
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(defWith4xx, 400, false, false)).isTrue();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(defWith4xx, 422, false, false)).isTrue();

        FallbackPolicy.FallbackTriggers customRateOnly = new FallbackPolicy.FallbackTriggers(
                "custom", List.of("rate_limit", "timeout"), false, false, List.of());
        assertThat(FallbackTriggerMatcher.shouldFallbackOnIoFailure(customRateOnly, CallOutcome.Failure.TIMEOUT)).isTrue();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnIoFailure(customRateOnly, CallOutcome.Failure.CONNECT)).isFalse();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(customRateOnly, 429, false, true)).isTrue();
        assertThat(FallbackTriggerMatcher.shouldFallbackOnHttpError(customRateOnly, 500, false, true)).isFalse();
    }

    @Test
    void inspectorDetectsEmptyAndRefusalAcrossProtocols() {
        OpenAiChatAdapter openai = new OpenAiChatAdapter();
        AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
        OpenAiResponsesAdapter responses = new OpenAiResponsesAdapter();
        FallbackPolicy.FallbackTriggers triggers = new FallbackPolicy.FallbackTriggers(
                "default", List.of(), true, true, List.of("I cannot assist", "无法满足"));

        // OpenAI Chat 空文本
        byte[] emptyChat = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"   \"},\"finish_reason\":\"stop\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(emptyChat, openai, "gpt-4o", triggers, JSON).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.EMPTY_RESPONSE);

        // OpenAI Chat 工具调用不算空响应
        byte[] toolChat = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\",\"function\":{\"name\":\"search\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(toolChat, openai, "gpt-4o", triggers, JSON).rejected())
                .isFalse();

        // OpenAI Chat content_filter 与 message.refusal
        byte[] filterChat = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"...\"},\"finish_reason\":\"content_filter\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(filterChat, openai, "gpt-4o", triggers, JSON).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.REFUSAL);

        byte[] refusalFieldChat = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"refusal\":\"Sorry\"},\"finish_reason\":\"stop\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(refusalFieldChat, openai, "gpt-4o", triggers, JSON).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.REFUSAL);

        // Anthropic stop_reason = refusal
        byte[] anthropicRefusal = "{\"id\":\"m1\",\"content\":[{\"type\":\"text\",\"text\":\"no\"}],\"stop_reason\":\"refusal\"}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(anthropicRefusal, anthropic, "claude", triggers, JSON).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.REFUSAL);

        // OpenAI Responses output refusal
        byte[] responsesRefusal = "{\"id\":\"r1\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"refusal\",\"refusal\":\"policy\"}]}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(ResponseQualityInspector.inspectRawJson(responsesRefusal, responses, "gpt-5", triggers, JSON).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.REFUSAL);

        // 关键词拒答（中文）
        CanonicalResponse kwRes = new CanonicalResponse("1", "m",
                List.of(new ContentPart.TextPart("抱歉，我无法满足该请求。")), StopReason.STOP, CanonicalUsage.EMPTY);
        assertThat(ResponseQualityInspector.inspectCanonical(kwRes, triggers).verdict())
                .isEqualTo(ResponseQualityInspector.Verdict.REFUSAL);
    }

    @Test
    void streamGateBuffersUntilDecidedAndRejectsEmptyOrRefusal() {
        FallbackPolicy.FallbackTriggers emptyOnly = new FallbackPolicy.FallbackTriggers(
                "default", List.of(), true, false, List.of());

        // 空流结束抛空响应降级
        var emptyGate = new ResponseQualityInspector.StreamQualityGate(emptyOnly);
        emptyGate.onCanonicalEvent(new CanonicalStreamEvent.MessageStart("id", "m"));
        assertThat(emptyGate.released()).isFalse();
        assertThatThrownBy(emptyGate::onStreamEnd)
                .isInstanceOf(ResponseFallbackTriggeredException.class)
                .extracting(e -> ((ResponseFallbackTriggeredException) e).fallbackReasonCode())
                .isEqualTo(ResponseQualityInspector.REASON_EMPTY);

        // 无关键词时收到首个非空文本立即放行
        var fastGate = new ResponseQualityInspector.StreamQualityGate(emptyOnly);
        fastGate.onCanonicalEvent(new CanonicalStreamEvent.TextDelta("Hello"));
        assertThat(fastGate.released()).isTrue();

        // 启用关键词时，短拒答流在窗口内被拦截
        FallbackPolicy.FallbackTriggers kwTriggers = new FallbackPolicy.FallbackTriggers(
                "default", List.of(), true, true, List.of("i cannot help"));
        var kwGate = new ResponseQualityInspector.StreamQualityGate(kwTriggers);
        kwGate.onCanonicalEvent(new CanonicalStreamEvent.TextDelta("Sorry, "));
        assertThat(kwGate.released()).isFalse();
        assertThatThrownBy(() -> kwGate.onCanonicalEvent(new CanonicalStreamEvent.TextDelta("I cannot help with that.")))
                .isInstanceOf(ResponseFallbackTriggeredException.class)
                .extracting(e -> ((ResponseFallbackTriggeredException) e).fallbackReasonCode())
                .isEqualTo(ResponseQualityInspector.REASON_REFUSAL);

        // 正常长流超过 256 字符后自动放行
        var longGate = new ResponseQualityInspector.StreamQualityGate(kwTriggers);
        longGate.onCanonicalEvent(new CanonicalStreamEvent.TextDelta("a".repeat(300)));
        assertThat(longGate.released()).isTrue();
    }

    @Test
    void routePlannerExpandsMixedPolicyAndDeduplicatesAutoChannels() {
        RelayCatalog catalog = mock(RelayCatalog.class);
        Channel ch1 = new Channel(1L, "ch-1", "openai", "http://1", "k1", null, Map.of("m1", "m1"), 20, 1, BigDecimal.ONE);
        Channel ch2 = new Channel(2L, "ch-2", "openai", "http://2", "k2", null, Map.of("m1", "m1", "m2", "m2"), 10, 1, BigDecimal.ONE);
        ModelPrice priceM2 = new ModelPrice("m2", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO);

        FallbackPolicy policy = new FallbackPolicy(
                true,
                FallbackPolicy.FallbackTriggers.defaults(),
                List.of(
                        new FallbackPolicy.Step("m1", 1L, false, null),
                        new FallbackPolicy.Step("m2", 2L, true, null),
                        new FallbackPolicy.Step("m1", null, false, null)));

        when(catalog.fallbackPolicy("m1")).thenReturn(Optional.of(policy));
        when(catalog.servingChannels("m1")).thenReturn(List.of(ch1, ch2));
        when(catalog.servingChannels("m2")).thenReturn(List.of(ch2));
        when(catalog.price("m2")).thenReturn(Optional.of(priceM2));

        FallbackRoutePlanner planner = new FallbackRoutePlanner(catalog, new AffinityChannelSelector());
        FallbackRoutePlanner.Plan plan = planner.plan("m1", "key1", "prefix", true);

        assertThat(plan.customPolicy()).isTrue();
        assertThat(plan.multiModel()).isTrue();
        assertThat(plan.anyChannelConfigured()).isTrue();
        // 步骤 1: ch1/m1; 步骤 2: ch2/m2 (ignoreBreaker=true); 步骤 3: 自动选 m1 跳过已排程的 ch1，只剩 ch2/m1
        assertThat(plan.executions()).hasSize(3);
        assertThat(plan.executions().get(0).channel().id()).isEqualTo(1L);
        assertThat(plan.executions().get(0).candidateModel()).isEqualTo("m1");
        assertThat(plan.executions().get(1).channel().id()).isEqualTo(2L);
        assertThat(plan.executions().get(1).candidateModel()).isEqualTo("m2");
        assertThat(plan.executions().get(1).ignoreBreaker()).isTrue();
        assertThat(plan.executions().get(2).channel().id()).isEqualTo(2L);
        assertThat(plan.executions().get(2).candidateModel()).isEqualTo("m1");
        assertThat(plan.hasMoreExecutableCandidates(0)).isTrue();
        assertThat(plan.hasMoreExecutableCandidates(2)).isFalse();
    }
}
