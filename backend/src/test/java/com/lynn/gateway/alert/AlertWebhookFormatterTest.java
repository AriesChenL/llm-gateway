package com.lynn.gateway.alert;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class AlertWebhookFormatterTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final AlertEvent sample = new AlertEvent(
            AlertEventType.CHANNEL_TRIPPED,
            "channel:1",
            "渠道 #1 已触发熔断",
            "触发原因：HTTP 429 限流",
            Map.of("渠道 ID", "#1", "上游状态码", "429"),
            Instant.parse("2026-12-14T08:00:00Z"));

    @Test
    void formatsFeishuSignedCardWecomSlackDiscordAndSignedGeneric() {
        var feishu = AlertWebhookFormatter.format(AlertProvider.FEISHU, sample, "my-secret", json);
        JsonNode feishuNode = json.readTree(feishu.body());
        assertThat(feishuNode.path("msg_type").asString()).isEqualTo("interactive");
        assertThat(feishuNode.path("timestamp").asString()).isEqualTo("1797235200");
        assertThat(feishuNode.path("sign").asString()).isNotBlank();
        assertThat(feishuNode.at("/card/header/template").asString()).isEqualTo("red");

        var wecom = AlertWebhookFormatter.format(AlertProvider.WECOM, sample, null, json);
        assertThat(json.readTree(wecom.body()).path("msgtype").asString()).isEqualTo("markdown");

        var slack = AlertWebhookFormatter.format(AlertProvider.SLACK, sample, null, json);
        assertThat(json.readTree(slack.body()).at("/attachments/0/color").asString()).isEqualTo("#dc2626");

        var discord = AlertWebhookFormatter.format(AlertProvider.DISCORD, sample, null, json);
        assertThat(json.readTree(discord.body()).at("/embeds/0/color").asInt()).isEqualTo(0xDC2626);

        var generic = AlertWebhookFormatter.format(AlertProvider.GENERIC, sample, "top-secret", json);
        assertThat(generic.extraHeaders()).containsEntry("X-Gateway-Event", "channel_tripped");
        assertThat(generic.extraHeaders().get("X-Gateway-Signature")).startsWith("sha256=");
        assertThat(json.readTree(generic.body()).path("event").asString()).isEqualTo("channel_tripped");
    }

    @Test
    void customChannelFormatterOverridesBuiltInStrategyAndLocalCooldownDeduplicates() {
        AlertChannelFormatter customSlack = new AlertChannelFormatter() {
            @Override
            public AlertProvider provider() {
                return AlertProvider.SLACK;
            }

            @Override
            public AlertWebhookFormatter.FormattedPayload format(AlertEvent event, String secret, JsonMapper mapper) {
                return new AlertWebhookFormatter.FormattedPayload("{\"custom\":true}", Map.of("X-Custom", "1"));
            }
        };
        AlertWebhookFormatter registry = new AlertWebhookFormatter(List.of(customSlack));
        var payload = registry.formatEvent(AlertProvider.SLACK, sample, null, json);
        assertThat(payload.body()).isEqualTo("{\"custom\":true}");
        assertThat(payload.extraHeaders()).containsEntry("X-Custom", "1");

        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-14T08:00:00Z"));
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        LocalAlertCooldownStore store = LocalAlertCooldownStore.withClock(clock);
        assertThat(store.tryAcquire("1:channel_tripped:channel:1", 60)).isTrue();
        assertThat(store.tryAcquire("1:channel_tripped:channel:1", 60)).isFalse();
        now.set(now.get().plusSeconds(61));
        assertThat(store.tryAcquire("1:channel_tripped:channel:1", 60)).isTrue();
    }
}
