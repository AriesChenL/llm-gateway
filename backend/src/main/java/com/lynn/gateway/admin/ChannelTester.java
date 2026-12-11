package com.lynn.gateway.admin;

import com.lynn.gateway.admin.dto.ChannelTestResult;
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
 * 后台「测试渠道」：用渠道配置发一个最小请求，看 Key 和网络通不通。
 * 不计费、不写 trace、不影响熔断统计，只把结果返回给管理员。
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
        List<String> models = entity.toSummary().models();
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
}
