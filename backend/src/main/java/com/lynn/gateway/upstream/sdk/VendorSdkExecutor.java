package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.admin.dto.ChannelTestResult;
import com.lynn.gateway.domain.Channel;
import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.protocol.ir.CanonicalMessage;
import com.lynn.gateway.protocol.ir.CanonicalRequest;
import com.lynn.gateway.protocol.ir.CanonicalResponse;
import com.lynn.gateway.protocol.ir.ContentPart;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * 厂商官方 Java SDK 统一执行接口（策略模式）。
 * 每种一等公民协议由各自官方 SDK 执行器实现非流式对话、流式 SSE 对话、模型列表拉取与连通性探测。
 */
public interface VendorSdkExecutor {

    Protocol protocol();

    /** 通过官方 SDK 发起非流式调用并解码为网关统一响应模型。 */
    CanonicalResponse complete(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest)
            throws SdkInvocationException;

    /** 通过官方 SDK 发起流式调用并逐帧回调统一流事件。 */
    void stream(Channel channel, CanonicalRequest request, HttpServletRequest clientRequest, SdkStreamCallback callback)
            throws SdkInvocationException, IOException;

    /** 通过官方 SDK 拉取上游可用模型名列表。 */
    List<String> listModels(Channel channel) throws SdkInvocationException;

    /** 通过官方 SDK 发起最小连通性探测（不计费、不记 Trace、不影响熔断）。 */
    default ChannelTestResult probe(Channel channel, String externalModel, String upstreamModel) {
        long started = System.nanoTime();
        CanonicalRequest probeReq = new CanonicalRequest(
                upstreamModel,
                false,
                List.of(),
                List.of(new CanonicalMessage(CanonicalMessage.Role.USER, List.of(new ContentPart.TextPart("ping")))),
                List.of(),
                null,
                null,
                null,
                16,
                List.of(),
                Map.of());
        try {
            CanonicalResponse res = complete(channel, probeReq, null);
            StringBuilder reply = new StringBuilder();
            for (ContentPart part : res.content()) {
                if (part instanceof ContentPart.TextPart(String text)) reply.append(text);
                else if (part instanceof ContentPart.ReasoningPart(String text) && reply.isEmpty()) reply.append(text);
            }
            String message = reply.isEmpty() ? "OK (" + res.stopReason() + ")" : reply.toString();
            if (message.length() > 500) message = message.substring(0, 500);
            return new ChannelTestResult(true, 200, elapsedMs(started), externalModel, upstreamModel, message);
        } catch (SdkInvocationException e) {
            String msg = e.errorBody().isBlank() ? e.getMessage() : e.errorBody();
            if (msg != null && msg.length() > 500) msg = msg.substring(0, 500);
            return new ChannelTestResult(false, e.statusCode(), elapsedMs(started), externalModel, upstreamModel, msg);
        }
    }

    /** 释放内部缓存的 SDK 客户端连接池。 */
    default void close() {}

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
