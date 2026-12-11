package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelTestResult;
import com.lynn.gateway.admin.dto.UpstreamModels;
import com.lynn.gateway.admin.dto.UpstreamModelsRequest;
import com.lynn.gateway.common.GatewayException;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.entity.ChannelEntity;
import com.lynn.gateway.protocol.ProtocolAdapter;
import com.lynn.gateway.repository.ChannelRepository;
import com.lynn.gateway.upstream.UpstreamClient;
import com.lynn.gateway.upstream.UpstreamResponse;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * 后台对上游的只读探测：「测试渠道」发一个最小请求看 Key 和网络通不通；「拉取模型列表」给渠道配置下拉框用。
 * 都不计费、不写 trace、不影响熔断统计。
 */
@Service
public class ChannelTester {
    private static final int SNIPPET = 500;

    private final ChannelRepository channels;
    private final UpstreamClient upstream;
    private final JsonMapper json;
    private final Map<String, ProtocolAdapter> adapters;

    public ChannelTester(ChannelRepository channels, UpstreamClient upstream, JsonMapper json,
                         List<ProtocolAdapter> adapters) {
        this.channels = channels;
        this.upstream = upstream;
        this.json = json;
        this.adapters = adapters.stream().collect(Collectors.toMap(ProtocolAdapter::id, Function.identity()));
    }

    public ChannelTestResult test(long channelId, String requestedModel) {
        ChannelEntity entity = channels.findById(channelId)
                .orElseThrow(() -> GatewayException.notFound("channel " + channelId + " not found"));
        Channel channel = entity.toChannel();
        List<String> models = List.copyOf(entity.getDeployments().keySet());
        String model = requestedModel == null || requestedModel.isBlank() ? models.getFirst() : requestedModel;
        if (!models.contains(model)) throw GatewayException.badRequest("channel does not serve model " + model);
        ProtocolAdapter protocol = adapters.get(channel.protocol());
        String upstreamModel = channel.upstreamModel(model);

        long started = System.nanoTime();
        try {
            UpstreamResponse res = upstream.send(channel, protocol,
                    json.writeValueAsBytes(protocol.probeBody(upstreamModel)), false, null);
            String body;
            try (InputStream in = res.body()) {
                body = new String(in.readNBytes(SNIPPET), StandardCharsets.UTF_8);
            }
            return new ChannelTestResult(res.status() / 100 == 2, res.status(), msSince(started), model, upstreamModel, body);
        } catch (IOException e) {
            return new ChannelTestResult(false, 0, msSince(started), model, upstreamModel, e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ChannelTestResult(false, 0, msSince(started), model, upstreamModel, "interrupted");
        }
    }

    private static long msSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** 用渠道配置调上游的「列出模型」接口，按名字排序返回；上游报错时把状态码和内容带回给管理员。 */
    public UpstreamModels upstreamModels(UpstreamModelsRequest req) {
        ChannelEntity stored = req.channelId() == null ? null : channels.findById(req.channelId())
                .orElseThrow(() -> GatewayException.notFound("channel " + req.channelId() + " not found"));
        String protocolId = req.protocol() != null ? req.protocol() : stored == null ? null : stored.toChannel().protocol();
        ProtocolAdapter protocol = adapters.get(protocolId);
        if (protocol == null) throw GatewayException.badRequest("protocol must be one of " + adapters.keySet());
        String baseUrl = req.baseUrl() != null && !req.baseUrl().isBlank() ? req.baseUrl().trim().replaceAll("/+$", "")
                : stored == null ? null : stored.toChannel().baseUrl();
        String key = req.apiKey() != null && !req.apiKey().isBlank() ? req.apiKey().trim()
                : stored == null ? null : stored.toChannel().apiKey();
        if (baseUrl == null || !baseUrl.matches("https?://[^/\\s]+.*")) throw GatewayException.badRequest("baseUrl must be an http(s) URL");
        if (key == null) throw GatewayException.badRequest("apiKey is required");

        Channel probe = new Channel(0, "probe", protocolId, baseUrl, key, Map.of(), 0, 1);
        try {
            UpstreamResponse res = upstream.get(probe, protocol, protocol.modelsPath());
            byte[] body;
            try (InputStream in = res.body()) {
                body = in.readAllBytes();
            }
            if (res.status() / 100 != 2) {
                throw new GatewayException(502, "upstream_error", "upstream returned HTTP " + res.status() + ": "
                        + new String(body, 0, Math.min(body.length, SNIPPET), StandardCharsets.UTF_8));
            }
            return new UpstreamModels(protocol.parseModelIds(json.readTree(body)).stream().distinct().sorted().toList());
        } catch (IOException e) {
            throw new GatewayException(502, "upstream_error", "cannot reach upstream: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GatewayException(502, "upstream_error", "interrupted");
        }
    }
}
