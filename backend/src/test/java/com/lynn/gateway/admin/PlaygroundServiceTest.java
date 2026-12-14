package com.lynn.gateway.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lynn.gateway.admin.dto.PlaygroundChatRequest;
import com.lynn.gateway.admin.dto.PlaygroundChatRequest.Message;
import com.lynn.gateway.billing.PricingCalculator;
import com.lynn.gateway.breaker.CallOutcome;
import com.lynn.gateway.breaker.ChannelHealth;
import com.lynn.gateway.breaker.ChannelHealthStatus;
import com.lynn.gateway.catalog.RelayCatalog;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.domain.ModelPrice;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.entity.RequestLogEntity;
import com.lynn.gateway.protocol.AnthropicMessagesAdapter;
import com.lynn.gateway.protocol.DeepSeekChatAdapter;
import com.lynn.gateway.protocol.GeminiGenerateContentAdapter;
import com.lynn.gateway.protocol.GlmChatAdapter;
import com.lynn.gateway.protocol.OpenAiChatAdapter;
import com.lynn.gateway.protocol.OpenAiResponsesAdapter;
import com.lynn.gateway.protocol.ProtocolRegistry;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.repository.RequestLogRepository;
import com.lynn.gateway.routing.AffinityChannelSelector;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamProperties;
import com.lynn.gateway.upstream.sdk.AnthropicSdkExecutor;
import com.lynn.gateway.upstream.sdk.DeepSeekSdkExecutor;
import com.lynn.gateway.upstream.sdk.GeminiSdkExecutor;
import com.lynn.gateway.upstream.sdk.GlmSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiResponsesSdkExecutor;
import com.lynn.gateway.upstream.sdk.OpenAiSdkExecutor;
import com.lynn.gateway.upstream.sdk.VendorSdkRegistry;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@link PlaygroundService} 单元测试（基于本地轻量 Mock HTTP 上游，无外网/无 Docker 依赖）：
 * 覆盖多轮消息组装、Anthropic {@code enablePromptCaching} 断点注入、非流式与 SSE 流式分片推送、
 * Prompt Caching 读写与命中率计算、跨协议 SDK 调用、指定渠道直测 vs 自动路由容灾、以及结构化报错返回。
 */
class PlaygroundServiceTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final UpstreamProperties upstreamProps = new UpstreamProperties(
            Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(5));
    private final List<AutoCloseable> resources = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        for (AutoCloseable c : resources) {
            try {
                c.close();
            } catch (Exception ignored) {
                // ignore cleanup error
            }
        }
        resources.clear();
    }

    private <T extends AutoCloseable> T track(T c) {
        resources.add(c);
        return c;
    }

    private Fixture newFixture() {
        RelayCatalog catalog = mock(RelayCatalog.class);
        ChannelRepository channelRepo = mock(ChannelRepository.class);
        ChannelHealth health = mock(ChannelHealth.class);
        when(health.tryAcquire(anyLong())).thenReturn(true);
        when(health.record(any(CallOutcome.class))).thenReturn(Optional.empty());

        List<RequestLogEntity> savedLogs = new CopyOnWriteArrayList<>();
        RequestLogRepository logRepo = mock(RequestLogRepository.class);
        when(logRepo.save(any(RequestLogEntity.class))).thenAnswer(inv -> {
            RequestLogEntity e = inv.getArgument(0);
            savedLogs.add(e);
            return e;
        });

        GlmChatAdapter glmAdapter = new GlmChatAdapter();
        ProtocolRegistry protocols = new ProtocolRegistry(List.of(
                new OpenAiChatAdapter(),
                new OpenAiResponsesAdapter(),
                new AnthropicMessagesAdapter(),
                new GeminiGenerateContentAdapter(),
                new DeepSeekChatAdapter(),
                glmAdapter));

        UpstreamClient upstream = new UpstreamClient(upstreamProps);
        track(upstream::shutdown);

        OpenAiSdkExecutor openAiSdk = new OpenAiSdkExecutor(upstreamProps);
        OpenAiResponsesSdkExecutor openAiResponsesSdk = new OpenAiResponsesSdkExecutor(upstreamProps);
        AnthropicSdkExecutor anthropicSdk = new AnthropicSdkExecutor(upstreamProps);
        GeminiSdkExecutor geminiSdk = new GeminiSdkExecutor(upstreamProps);
        DeepSeekSdkExecutor deepSeekSdk = new DeepSeekSdkExecutor(upstreamProps);
        GlmSdkExecutor glmSdk = new GlmSdkExecutor(upstreamProps, upstream, glmAdapter, json);
        VendorSdkRegistry sdkRegistry = new VendorSdkRegistry(List.of(
                openAiSdk, openAiResponsesSdk, anthropicSdk, geminiSdk, deepSeekSdk, glmSdk));
        track(() -> {
            openAiSdk.close();
            openAiResponsesSdk.close();
            anthropicSdk.close();
            geminiSdk.close();
            deepSeekSdk.close();
            glmSdk.close();
        });

        PlaygroundService service = new PlaygroundService(
                catalog,
                channelRepo,
                new AffinityChannelSelector(),
                health,
                protocols,
                sdkRegistry,
                upstream,
                new PricingCalculator(),
                logRepo,
                json);

        return new Fixture(service, catalog, channelRepo, health, savedLogs);
    }

    private record Fixture(
            PlaygroundService service,
            RelayCatalog catalog,
            ChannelRepository channelRepo,
            ChannelHealth health,
            List<RequestLogEntity> savedLogs) {}

    @Test
    void multiTurnOpenAiNonStreamComputesCacheHitRateReasoningCostAndPersistsTrace() throws Exception {
        MockUpstream mockUp = track(new MockUpstream());
        mockUp.responseBody = """
                {
                  "id": "chatcmpl-test-1",
                  "object": "chat.completion",
                  "model": "gpt-4.1-2025",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant",
                      "reasoning_content": "先检查上下文",
                      "content": "第二轮回复：缓存已命中！"
                    },
                    "finish_reason": "stop"
                  }],
                  "usage": {
                    "prompt_tokens": 2000,
                    "completion_tokens": 150,
                    "total_tokens": 2150,
                    "prompt_tokens_details": {
                      "cached_tokens": 1600,
                      "cache_write_tokens": 100
                    },
                    "completion_tokens_details": {
                      "reasoning_tokens": 40
                    }
                  }
                }
                """;

        Fixture fx = newFixture();
        when(fx.catalog.resolveModel("gpt4-alias")).thenReturn(Optional.of("gpt-4.1"));
        when(fx.catalog.price("gpt-4.1")).thenReturn(Optional.of(new ModelPrice(
                "gpt-4.1",
                new BigDecimal("2.00"),
                new BigDecimal("8.00"),
                new BigDecimal("0.50"),
                new BigDecimal("2.50"))));

        Channel ch = new Channel(11L, "OpenAI 主渠道", "openai", mockUp.url(), "sk-upstream-secret",
                null, Map.of("gpt-4.1", "gpt-4.1-2025"), 10, 1);
        when(fx.catalog.servingChannels("gpt-4.1")).thenReturn(List.of(ch));

        PlaygroundChatRequest req = new PlaygroundChatRequest(
                "gpt4-alias",
                "openai",
                null,
                false,
                "你是一位严谨的架构师。",
                List.of(
                        new Message("user", "第一轮问题"),
                        new Message("assistant", "第一轮回答"),
                        new Message("user", "继续追问")),
                0.3,
                512,
                false);

        MockHttpServletResponse res = new MockHttpServletResponse();
        fx.service.chat(req, res);

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getHeader("x-trace-id")).isNotBlank();

        // 验证上游收到的真实多轮请求体（含 system + 3 条历史 + 映射后的上游模型名）
        assertThat(mockUp.capturedPaths).containsExactly("/v1/chat/completions");
        JsonNode sentToUpstream = json.readTree(mockUp.capturedBodies.getFirst());
        assertThat(sentToUpstream.path("model").asString()).isEqualTo("gpt-4.1-2025");
        assertThat(sentToUpstream.path("temperature").asDouble()).isCloseTo(0.3, within(1e-6));
        assertThat(sentToUpstream.path("max_tokens").asInt()).isEqualTo(512);
        assertThat(sentToUpstream.path("messages")).hasSize(4);
        assertThat(sentToUpstream.path("messages").get(0).path("role").asString()).isEqualTo("system");
        assertThat(sentToUpstream.path("messages").get(3).path("content").asString()).isEqualTo("继续追问");

        // 验证返回的观测结果
        JsonNode out = json.readTree(res.getContentAsString(StandardCharsets.UTF_8));
        assertThat(out.path("traceId").asString()).isEqualTo(res.getHeader("x-trace-id"));
        assertThat(out.path("traceStored").asBoolean()).isTrue();

        // 脱敏请求头不包含真实上游密钥
        assertThat(out.path("request").path("path").asString()).isEqualTo("/v1/chat/completions");
        assertThat(out.path("request").path("headers").path("Authorization").asString()).doesNotContain("sk-upstream-secret");
        assertThat(out.path("request").path("body").path("model").asString()).isEqualTo("gpt4-alias");

        // 路由信息
        assertThat(out.path("routing").path("channelId").asLong()).isEqualTo(11L);
        assertThat(out.path("routing").path("channelName").asString()).isEqualTo("OpenAI 主渠道");
        assertThat(out.path("routing").path("upstreamModel").asString()).isEqualTo("gpt-4.1-2025");
        assertThat(out.path("routing").path("proxyUsed").asBoolean()).isFalse();
        assertThat(out.path("routing").path("failoverCount").asInt()).isEqualTo(0);

        // Prompt Caching 与用量口径：300 uncached + 1600 read + 100 write = 2000 total -> 80% 命中
        JsonNode usage = out.path("usage");
        assertThat(usage.path("uncachedInputTokens").asLong()).isEqualTo(300L);
        assertThat(usage.path("inputTokens").asLong()).isEqualTo(300L);
        assertThat(usage.path("cacheReadTokens").asLong()).isEqualTo(1600L);
        assertThat(usage.path("cacheCreationTokens").asLong()).isEqualTo(100L);
        assertThat(usage.path("totalInputTokens").asLong()).isEqualTo(2000L);
        assertThat(usage.path("outputTokens").asLong()).isEqualTo(150L);
        assertThat(usage.path("reasoningTokens").asLong()).isEqualTo(40L);
        assertThat(usage.path("cacheHitRate").asDouble()).isCloseTo(0.8, within(1e-6));
        // 费用：(300*2 + 150*8 + 1600*0.5 + 100*2.5) / 1_000_000 = 2850 / 1_000_000 = 0.00285
        assertThat(new BigDecimal(usage.path("costUsd").asString())).isEqualByComparingTo("0.00285");

        // 助手回复提取
        assertThat(out.path("assistant").path("content").asString()).isEqualTo("第二轮回复：缓存已命中！");
        assertThat(out.path("assistant").path("reasoningContent").asString()).isEqualTo("先检查上下文");
        assertThat(out.path("assistant").path("finishReason").asString()).isEqualTo("stop");

        // Trace 落库验证（别名 requestedModel 完整保留）
        assertThat(fx.savedLogs).hasSize(1);
        assertThat(fx.savedLogs.getFirst().toLog().model()).isEqualTo("gpt-4.1");
        assertThat(fx.savedLogs.getFirst().toLog().requestedModel()).isEqualTo("gpt4-alias");
        assertThat(fx.savedLogs.getFirst().toLog().cacheReadTokens()).isEqualTo(1600L);
    }

    @Test
    void anthropicPromptCachingInjectsCacheControlAndStreamsMetaChunksDone() throws Exception {
        MockUpstream mockUp = track(new MockUpstream());
        mockUp.contentType = "text/event-stream; charset=utf-8";
        mockUp.responseBody = String.join("\n",
                "event: message_start",
                "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_01abc\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-sonnet-4-5\",\"content\":[],\"usage\":{\"input_tokens\":200,\"cache_read_input_tokens\":1500,\"cache_creation_input_tokens\":300,\"output_tokens\":1}}}",
                "",
                "event: content_block_start",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}",
                "",
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"分析缓存前缀…\"}}",
                "",
                "event: content_block_stop",
                "data: {\"type\":\"content_block_stop\",\"index\":0}",
                "",
                "event: content_block_start",
                "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                "",
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"你好，\"}}",
                "",
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"缓存命中 75%！\"}}",
                "",
                "event: content_block_stop",
                "data: {\"type\":\"content_block_stop\",\"index\":1}",
                "",
                "event: message_delta",
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":88}}",
                "",
                "event: message_stop",
                "data: {\"type\":\"message_stop\"}",
                "", "");

        Fixture fx = newFixture();
        when(fx.catalog.resolveModel("claude-sonnet-4-5")).thenReturn(Optional.of("claude-sonnet-4-5"));
        when(fx.catalog.price("claude-sonnet-4-5")).thenReturn(Optional.of(new ModelPrice(
                "claude-sonnet-4-5",
                new BigDecimal("3.00"),
                new BigDecimal("15.00"),
                new BigDecimal("0.30"),
                new BigDecimal("3.75"))));

        Channel ch = new Channel(22L, "Anthropic 官方", "anthropic", mockUp.url(), "sk-ant-live",
                null, Map.of("claude-sonnet-4-5", "claude-sonnet-4-5-20250929"), 10, 1);
        when(fx.catalog.servingChannels("claude-sonnet-4-5")).thenReturn(List.of(ch));

        PlaygroundChatRequest req = new PlaygroundChatRequest(
                "claude-sonnet-4-5",
                "anthropic",
                null,
                true,
                "超长系统上下文指令……",
                List.of(
                        new Message("user", "第一轮问题"),
                        new Message("assistant", "第一轮回复"),
                        new Message("user", "第二轮追问")),
                null,
                1024,
                true);

        MockHttpServletResponse res = new MockHttpServletResponse();
        fx.service.chat(req, res);

        assertThat(res.getStatus()).isEqualTo(200);
        assertThat(res.getContentType()).startsWith("text/event-stream");

        // 验证注入的 Anthropic cache_control 断点：system 与最后一条消息均带 ephemeral 断点，历史前两条不带
        JsonNode sent = json.readTree(mockUp.capturedBodies.getFirst());
        assertThat(sent.path("system").isArray()).isTrue();
        assertThat(sent.path("system").get(0).path("cache_control").path("type").asString()).isEqualTo("ephemeral");
        assertThat(sent.path("messages").get(0).path("content").isString()).isTrue();
        assertThat(sent.path("messages").get(1).path("content").isString()).isTrue();
        JsonNode lastMsgContent = sent.path("messages").get(2).path("content");
        assertThat(lastMsgContent.isArray()).isTrue();
        assertThat(lastMsgContent.get(0).path("cache_control").path("type").asString()).isEqualTo("ephemeral");

        // 解析 SSE 事件流：meta + chunks + done
        List<ParsedSse> events = parseSse(res.getContentAsString(StandardCharsets.UTF_8));
        assertThat(events).isNotEmpty();
        assertThat(events.getFirst().event()).isEqualTo("meta");
        assertThat(events.getLast().event()).isEqualTo("done");

        List<ParsedSse> chunks = events.stream().filter(e -> "chunk".equals(e.event())).toList();
        assertThat(chunks).hasSize(10);

        StringBuilder streamedText = new StringBuilder();
        StringBuilder streamedReasoning = new StringBuilder();
        for (ParsedSse c : chunks) {
            JsonNode cn = json.readTree(c.data());
            streamedText.append(cn.path("textDelta").asString(""));
            streamedReasoning.append(cn.path("reasoningDelta").asString(""));
            assertThat(cn.path("sseEvent").path("index").asInt()).isGreaterThan(0);
        }
        assertThat(streamedReasoning.toString()).isEqualTo("分析缓存前缀…");
        assertThat(streamedText.toString()).isEqualTo("你好，缓存命中 75%！");

        JsonNode done = json.readTree(events.getLast().data());
        assertThat(done.path("traceStored").asBoolean()).isTrue();
        assertThat(done.path("usage").path("uncachedInputTokens").asLong()).isEqualTo(200L);
        assertThat(done.path("usage").path("cacheReadTokens").asLong()).isEqualTo(1500L);
        assertThat(done.path("usage").path("cacheCreationTokens").asLong()).isEqualTo(300L);
        assertThat(done.path("usage").path("totalInputTokens").asLong()).isEqualTo(2000L);
        assertThat(done.path("usage").path("cacheHitRate").asDouble()).isCloseTo(0.75, within(1e-6));
        assertThat(done.path("usage").path("outputTokens").asLong()).isEqualTo(88L);
        assertThat(done.path("assistant").path("content").asString()).isEqualTo("你好，缓存命中 75%！");
        assertThat(done.path("assistant").path("reasoningContent").asString()).isEqualTo("分析缓存前缀…");
        assertThat(done.path("assistant").path("finishReason").asString()).isEqualTo("end_turn");
        assertThat(done.path("response").path("rawSseEvents")).hasSize(10);
        assertThat(done.path("response").path("body").path("type").asString()).isEqualTo("message");
        assertThat(done.path("response").path("body").path("usage").path("cache_read_input_tokens").asLong()).isEqualTo(1500L);
    }

    @Test
    void crossProtocolOpenAiIngressToAnthropicSdkStreamsOpenAiFrames() throws Exception {
        MockUpstream mockAnthropic = track(new MockUpstream());
        mockAnthropic.contentType = "text/event-stream; charset=utf-8";
        mockAnthropic.responseBody = String.join("\n",
                "event: message_start",
                "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_xproto\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-sonnet-4-5\",\"content\":[],\"usage\":{\"input_tokens\":50,\"cache_read_input_tokens\":200,\"cache_creation_input_tokens\":0,\"output_tokens\":0}}}",
                "",
                "event: content_block_start",
                "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}",
                "",
                "event: content_block_delta",
                "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"跨协议成功\"}}",
                "",
                "event: content_block_stop",
                "data: {\"type\":\"content_block_stop\",\"index\":0}",
                "",
                "event: message_delta",
                "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":12}}",
                "",
                "event: message_stop",
                "data: {\"type\":\"message_stop\"}",
                "", "");

        Fixture fx = newFixture();
        when(fx.catalog.resolveModel("claude-sonnet-4-5")).thenReturn(Optional.of("claude-sonnet-4-5"));
        when(fx.catalog.price("claude-sonnet-4-5")).thenReturn(Optional.empty());

        Channel ch = new Channel(33L, "Anthropic 跨协议渠道", "anthropic", mockAnthropic.url(), "sk-ant-x",
                null, Map.of("claude-sonnet-4-5", "claude-sonnet-4-5"), 10, 1);
        when(fx.catalog.servingChannels("claude-sonnet-4-5")).thenReturn(List.of(ch));

        PlaygroundChatRequest req = new PlaygroundChatRequest(
                "claude-sonnet-4-5",
                "openai",
                null,
                true,
                "系统提示",
                List.of(new Message("user", "测试跨协议")),
                null,
                256,
                false);

        MockHttpServletResponse res = new MockHttpServletResponse();
        fx.service.chat(req, res);

        List<ParsedSse> events = parseSse(res.getContentAsString(StandardCharsets.UTF_8));
        assertThat(events.getFirst().event()).isEqualTo("meta");
        assertThat(events.getLast().event()).isEqualTo("done");

        JsonNode done = json.readTree(events.getLast().data());
        assertThat(done.path("routing").path("upstreamProtocol").asString()).isEqualTo("anthropic");
        assertThat(done.path("assistant").path("content").asString()).isEqualTo("跨协议成功");
        assertThat(done.path("response").path("body").path("object").asString()).isEqualTo("chat.completion");
        assertThat(done.path("usage").path("cacheReadTokens").asLong()).isEqualTo(200L);
        assertThat(done.path("usage").path("cacheHitRate").asDouble()).isCloseTo(0.8, within(1e-6));
    }

    @Test
    void autoRoutingSkipsBrokenChannelAndFailsOverWhileDirectChannelTargetsDirectly() throws Exception {
        MockUpstream failingUp = track(new MockUpstream());
        failingUp.status = 500;
        failingUp.responseBody = "{\"error\":{\"type\":\"server_error\",\"message\":\"upstream overloaded\"}}";

        MockUpstream healthyUp = track(new MockUpstream());
        healthyUp.responseBody = """
                {
                  "id": "resp_ok_1",
                  "object": "response",
                  "status": "completed",
                  "model": "gpt-4.1",
                  "output": [{
                    "id": "msg_1",
                    "type": "message",
                    "status": "completed",
                    "role": "assistant",
                    "content": [{"type": "output_text", "text": "容灾成功", "annotations": []}]
                  }],
                  "usage": {
                    "input_tokens": 100,
                    "input_tokens_details": {"cached_tokens": 50},
                    "output_tokens": 20,
                    "total_tokens": 120
                  }
                }
                """;

        Fixture fx = newFixture();
        when(fx.catalog.resolveModel("gpt-4.1")).thenReturn(Optional.of("gpt-4.1"));
        when(fx.catalog.price("gpt-4.1")).thenReturn(Optional.empty());

        Channel trippedCh = new Channel(1L, "熔断渠道", "openai_responses", "http://127.0.0.1:1", "k1",
                null, Map.of("gpt-4.1", "gpt-4.1"), 30, 1);
        Channel failingCh = new Channel(2L, "故障渠道", "openai_responses", failingUp.url(), "k2",
                null, Map.of("gpt-4.1", "gpt-4.1"), 20, 1);
        Channel healthyCh = new Channel(3L, "健康渠道", "openai_responses", healthyUp.url(), "k3",
                null, Map.of("gpt-4.1", "gpt-4.1"), 10, 1);

        when(fx.catalog.servingChannels("gpt-4.1")).thenReturn(List.of(trippedCh, failingCh, healthyCh));
        when(fx.health.tryAcquire(1L)).thenReturn(false);
        when(fx.health.status(1L)).thenReturn(new ChannelHealthStatus(
                1L, "OPEN", 100f, 5, java.time.Instant.now().plusSeconds(60), "连续 500"));

        // 1) 自动路由：跳过熔断渠道 #1，尝试渠道 #2 得 500 触发切换，最终渠道 #3 成功
        PlaygroundChatRequest autoReq = new PlaygroundChatRequest(
                "gpt-4.1", "openai_responses", null, false, null,
                List.of(new Message("user", "ping")), null, null, false);
        MockHttpServletResponse autoRes = new MockHttpServletResponse();
        fx.service.chat(autoReq, autoRes);

        assertThat(autoRes.getStatus()).isEqualTo(200);
        JsonNode autoJson = json.readTree(autoRes.getContentAsString(StandardCharsets.UTF_8));
        assertThat(autoJson.path("routing").path("channelId").asLong()).isEqualTo(3L);
        assertThat(autoJson.path("routing").path("failoverCount").asInt()).isEqualTo(2);
        assertThat(autoJson.path("routing").path("attempts")).hasSize(3);
        assertThat(autoJson.path("routing").path("attempts").get(0).path("status").asInt()).isEqualTo(-1);
        assertThat(autoJson.path("routing").path("attempts").get(1).path("status").asInt()).isEqualTo(500);
        assertThat(autoJson.path("routing").path("attempts").get(2).path("status").asInt()).isEqualTo(200);
        assertThat(autoJson.path("assistant").path("content").asString()).isEqualTo("容灾成功");
        assertThat(autoJson.path("usage").path("cacheHitRate").asDouble()).isCloseTo(0.5, within(1e-6));

        // 2) 定向直测渠道 #2：不跳过也不切换，直接暴露上游 500 真实错误且不触发熔断 acquire
        ChannelEntity failingEntity = channelEntity(2L, "故障渠道", "openai_responses", failingUp.url(), "k2",
                Map.of("gpt-4.1", "gpt-4.1"));
        when(fx.channelRepo.findById(2L)).thenReturn(Optional.of(failingEntity));

        PlaygroundChatRequest directReq = new PlaygroundChatRequest(
                "gpt-4.1", "openai_responses", 2L, false, null,
                List.of(new Message("user", "ping")), null, null, false);
        MockHttpServletResponse directRes = new MockHttpServletResponse();
        fx.service.chat(directReq, directRes);

        assertThat(directRes.getStatus()).isEqualTo(500);
        JsonNode directJson = json.readTree(directRes.getContentAsString(StandardCharsets.UTF_8));
        assertThat(directJson.path("error").asBoolean()).isTrue();
        assertThat(directJson.path("status").asInt()).isEqualTo(500);
        assertThat(directJson.path("message").asString()).contains("upstream overloaded");
        assertThat(directJson.path("rawError").asString()).contains("upstream overloaded");
        assertThat(directJson.path("routing").path("attempts")).hasSize(1);
        assertThat(directJson.path("routing").path("channelId").asLong()).isEqualTo(2L);
    }

    @Test
    void upstreamErrorsReturnStructuredPayloadWithoutSwallowingRealError() throws Exception {
        MockUpstream authFailUp = track(new MockUpstream());
        authFailUp.status = 401;
        authFailUp.responseBody = "{\"error\":{\"type\":\"authentication_error\",\"message\":\"invalid upstream key sk-xxx\"}}";

        Fixture fx = newFixture();
        when(fx.catalog.resolveModel("gpt-4.1")).thenReturn(Optional.of("gpt-4.1"));
        ChannelEntity entity = channelEntity(9L, "错误 Key 渠道", "openai", authFailUp.url(), "bad-key",
                Map.of("gpt-4.1", "gpt-4.1"));
        when(fx.channelRepo.findById(9L)).thenReturn(Optional.of(entity));

        // 非流式上游 401：HTTP 状态码映射为 502（防管理端误登出），但 body.status 保留真实 401 与原文
        MockHttpServletResponse nonStreamRes = new MockHttpServletResponse();
        fx.service.chat(new PlaygroundChatRequest(
                "gpt-4.1", "openai", 9L, false, null, List.of(new Message("user", "hi")), null, null, false), nonStreamRes);
        assertThat(nonStreamRes.getStatus()).isEqualTo(502);
        JsonNode nsJson = json.readTree(nonStreamRes.getContentAsString(StandardCharsets.UTF_8));
        assertThat(nsJson.path("error").asBoolean()).isTrue();
        assertThat(nsJson.path("status").asInt()).isEqualTo(401);
        assertThat(nsJson.path("message").asString()).contains("invalid upstream key");
        assertThat(nsJson.path("rawError").asString()).contains("authentication_error");
        assertThat(nsJson.path("request").path("path").asString()).isEqualTo("/v1/chat/completions");
        assertThat(nsJson.path("traceStored").asBoolean()).isTrue();

        // 流式上游 401：推送 event: meta 后推送结构化 event: error
        MockHttpServletResponse streamRes = new MockHttpServletResponse();
        fx.service.chat(new PlaygroundChatRequest(
                "gpt-4.1", "openai", 9L, true, null, List.of(new Message("user", "hi")), null, null, false), streamRes);
        assertThat(streamRes.getStatus()).isEqualTo(200);
        List<ParsedSse> sse = parseSse(streamRes.getContentAsString(StandardCharsets.UTF_8));
        assertThat(sse).hasSize(2);
        assertThat(sse.get(0).event()).isEqualTo("meta");
        assertThat(sse.get(1).event()).isEqualTo("error");
        JsonNode errData = json.readTree(sse.get(1).data());
        assertThat(errData.path("status").asInt()).isEqualTo(401);
        assertThat(errData.path("rawError").asString()).contains("invalid upstream key");

        // 定向渠道调用不污染熔断器
        verify(fx.health, never()).tryAcquire(9L);

        // 未知模型返回结构化 404
        when(fx.catalog.resolveModel("missing-model")).thenReturn(Optional.empty());
        MockHttpServletResponse missingRes = new MockHttpServletResponse();
        fx.service.chat(new PlaygroundChatRequest(
                "missing-model", "openai", null, false, null, List.of(new Message("user", "hi")), null, null, false), missingRes);
        assertThat(missingRes.getStatus()).isEqualTo(404);
        assertThat(json.readTree(missingRes.getContentAsString(StandardCharsets.UTF_8)).path("errorType").asString())
                .isEqualTo("model_not_found");
    }

    // ---------- 测试辅助工具 ----------

    private record ParsedSse(String event, String data) {}

    private static List<ParsedSse> parseSse(String raw) {
        List<ParsedSse> out = new ArrayList<>();
        String event = null;
        StringBuilder data = new StringBuilder();
        for (String line : raw.split("\r?\n", -1)) {
            if (line.isEmpty()) {
                if (!data.isEmpty()) {
                    out.add(new ParsedSse(event, data.toString()));
                    event = null;
                    data.setLength(0);
                }
            } else if (line.startsWith("event:")) {
                event = line.substring(6).trim();
            } else if (line.startsWith("data:")) {
                String p = line.substring(5);
                if (p.startsWith(" ")) p = p.substring(1);
                if (!data.isEmpty()) data.append('\n');
                data.append(p);
            }
        }
        if (!data.isEmpty()) {
            out.add(new ParsedSse(event, data.toString()));
        }
        return out;
    }

    private static ChannelEntity channelEntity(long id, String name, String protocol, String baseUrl,
                                               String apiKey, Map<String, String> deployments) throws Exception {
        ChannelEntity entity = new ChannelEntity(apiKey);
        entity.configure(name, protocol, baseUrl, null, deployments, 10, 1, true);
        Field f = ChannelEntity.class.getDeclaredField("id");
        f.setAccessible(true);
        f.set(entity, id);
        return entity;
    }

    private static final class MockUpstream implements AutoCloseable {
        final HttpServer server;
        final List<String> capturedPaths = new CopyOnWriteArrayList<>();
        final List<String> capturedBodies = new CopyOnWriteArrayList<>();
        volatile int status = 200;
        volatile String contentType = "application/json; charset=utf-8";
        volatile String responseBody = "{}";

        MockUpstream() throws IOException {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            this.server.createContext("/", this::handle);
            this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            this.server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        private void handle(HttpExchange ex) throws IOException {
            capturedPaths.add(ex.getRequestURI().getPath());
            capturedBodies.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
