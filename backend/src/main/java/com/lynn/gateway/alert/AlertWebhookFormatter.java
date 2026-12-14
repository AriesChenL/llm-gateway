package com.lynn.gateway.alert;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * 告警载荷格式化注册表：内置飞书交互卡片、企业微信 Markdown、Slack、Discord 与带 HMAC 签名的通用 JSON 策略，
 * 并支持通过 {@link AlertChannelFormatter} Spring Bean 覆盖或扩展新渠道，遵循开闭原则。
 */
public final class AlertWebhookFormatter {
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);

    public record FormattedPayload(String body, Map<String, String> extraHeaders) {}

    private static final Map<AlertProvider, AlertChannelFormatter> BUILTINS = buildDefaults();

    private final Map<AlertProvider, AlertChannelFormatter> registry;

    public AlertWebhookFormatter(List<AlertChannelFormatter> customFormatters) {
        EnumMap<AlertProvider, AlertChannelFormatter> map = new EnumMap<>(BUILTINS);
        if (customFormatters != null) {
            for (AlertChannelFormatter f : customFormatters) {
                if (f != null && f.provider() != null) {
                    map.put(f.provider(), f);
                }
            }
        }
        this.registry = Map.copyOf(map);
    }

    public FormattedPayload formatEvent(AlertProvider provider, AlertEvent event, String secret, JsonMapper json) {
        AlertChannelFormatter formatter = registry.getOrDefault(provider, BUILTINS.get(AlertProvider.GENERIC));
        return formatter.format(event, secret, json);
    }

    /** 使用内置格式化策略（供单测及静态调用）。 */
    public static FormattedPayload format(AlertProvider provider, AlertEvent event, String secret, JsonMapper json) {
        AlertChannelFormatter formatter = BUILTINS.getOrDefault(provider, BUILTINS.get(AlertProvider.GENERIC));
        return formatter.format(event, secret, json);
    }

    private static Map<AlertProvider, AlertChannelFormatter> buildDefaults() {
        EnumMap<AlertProvider, AlertChannelFormatter> map = new EnumMap<>(AlertProvider.class);
        map.put(AlertProvider.FEISHU, of(AlertProvider.FEISHU,
                (e, s, j) -> new FormattedPayload(j.writeValueAsString(feishuCard(e, s)), Map.of())));
        map.put(AlertProvider.WECOM, of(AlertProvider.WECOM,
                (e, _, j) -> new FormattedPayload(j.writeValueAsString(wecomMarkdown(e)), Map.of())));
        map.put(AlertProvider.SLACK, of(AlertProvider.SLACK,
                (e, _, j) -> new FormattedPayload(j.writeValueAsString(slackPayload(e)), Map.of())));
        map.put(AlertProvider.DISCORD, of(AlertProvider.DISCORD,
                (e, _, j) -> new FormattedPayload(j.writeValueAsString(discordPayload(e)), Map.of())));
        map.put(AlertProvider.GENERIC, of(AlertProvider.GENERIC, AlertWebhookFormatter::formatGeneric));
        return Map.copyOf(map);
    }

    @FunctionalInterface
    private interface FormatFn {
        FormattedPayload apply(AlertEvent event, String secret, JsonMapper json);
    }

    private static AlertChannelFormatter of(AlertProvider provider, FormatFn fn) {
        return new AlertChannelFormatter() {
            @Override
            public AlertProvider provider() {
                return provider;
            }

            @Override
            public FormattedPayload format(AlertEvent event, String secret, JsonMapper json) {
                return fn.apply(event, secret, json);
            }
        };
    }

    private static ObjectNode feishuCard(AlertEvent event, String secret) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        if (secret != null && !secret.isBlank()) {
            long ts = event.occurredAt().getEpochSecond();
            root.put("timestamp", Long.toString(ts));
            root.put("sign", feishuSign(ts, secret));
        }
        root.put("msg_type", "interactive");
        ObjectNode card = root.putObject("card");
        ObjectNode header = card.putObject("header");
        header.put("template", switch (event.type().level()) {
            case "danger" -> "red";
            case "ok" -> "green";
            default -> "orange";
        });
        header.putObject("title").put("tag", "plain_text").put("content", "[LLM Gateway] " + event.title());

        ArrayNode elements = card.putArray("elements");
        StringBuilder md = new StringBuilder();
        md.append(event.summary()).append("\n");
        for (Map.Entry<String, String> e : event.fields().entrySet()) {
            md.append("\n**").append(e.getKey()).append("：** ").append(e.getValue());
        }
        md.append("\n\n**时间：** ").append(TIME_FMT.format(event.occurredAt()));
        elements.addObject().put("tag", "markdown").put("content", md.toString());
        return root;
    }

    private static ObjectNode wecomMarkdown(AlertEvent event) {
        String color = "ok".equals(event.type().level()) ? "info" : "warning";
        StringBuilder md = new StringBuilder();
        md.append("## <font color=\"").append(color).append("\">[LLM Gateway] ")
                .append(event.title()).append("</font>\n");
        md.append("> ").append(event.summary()).append("\n");
        for (Map.Entry<String, String> e : event.fields().entrySet()) {
            md.append("> **").append(e.getKey()).append("**：").append(e.getValue()).append("\n");
        }
        md.append("> **时间**：").append(TIME_FMT.format(event.occurredAt()));

        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("msgtype", "markdown");
        root.putObject("markdown").put("content", md.toString());
        return root;
    }

    private static ObjectNode slackPayload(AlertEvent event) {
        String color = switch (event.type().level()) {
            case "danger" -> "#dc2626";
            case "ok" -> "#16a34a";
            default -> "#d97706";
        };
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode attachments = root.putArray("attachments");
        ObjectNode att = attachments.addObject();
        att.put("color", color);
        att.put("title", "[LLM Gateway] " + event.title());
        att.put("text", event.summary());
        ArrayNode fields = att.putArray("fields");
        for (Map.Entry<String, String> e : event.fields().entrySet()) {
            fields.addObject().put("title", e.getKey()).put("value", e.getValue()).put("short", true);
        }
        att.put("footer", "LLM Gateway · " + TIME_FMT.format(event.occurredAt()));
        return root;
    }

    private static ObjectNode discordPayload(AlertEvent event) {
        int color = switch (event.type().level()) {
            case "danger" -> 0xDC2626;
            case "ok" -> 0x16A34A;
            default -> 0xD97706;
        };
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        ArrayNode embeds = root.putArray("embeds");
        ObjectNode embed = embeds.addObject();
        embed.put("title", "[LLM Gateway] " + event.title());
        embed.put("description", event.summary());
        embed.put("color", color);
        embed.put("timestamp", event.occurredAt().toString());
        ArrayNode fields = embed.putArray("fields");
        for (Map.Entry<String, String> e : event.fields().entrySet()) {
            fields.addObject().put("name", e.getKey()).put("value", e.getValue()).put("inline", true);
        }
        return root;
    }

    private static FormattedPayload formatGeneric(AlertEvent event, String secret, JsonMapper json) {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("event", event.type().code());
        root.put("level", event.type().level());
        root.put("target", event.targetKey());
        root.put("title", event.title());
        root.put("summary", event.summary());
        root.put("occurredAt", event.occurredAt().toString());
        ObjectNode fields = root.putObject("fields");
        for (Map.Entry<String, String> e : event.fields().entrySet()) {
            fields.put(e.getKey(), e.getValue());
        }
        String body = json.writeValueAsString(root);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Gateway-Event", event.type().code());
        if (secret != null && !secret.isBlank()) {
            headers.put("X-Gateway-Signature", "sha256=" + hmacSha256Hex(secret, body));
        }
        return new FormattedPayload(body, headers);
    }

    /** 飞书自定义机器人签名算法：以 {@code timestamp + "\n" + secret} 为密钥做空报文 HmacSHA256 后 Base64。 */
    static String feishuSign(long timestampSeconds, String secret) {
        String keyStr = timestampSeconds + "\n" + secret;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyStr.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getEncoder().encodeToString(mac.doFinal(new byte[0]));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    static String hmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
