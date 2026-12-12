package com.lynn.gateway.protocol.ir;

import java.util.List;

/** 网关内部统一非流式响应模型。 */
public record CanonicalResponse(
        String id,
        String model,
        List<ContentPart> content,
        StopReason stopReason,
        CanonicalUsage usage) {

    public CanonicalResponse {
        content = content == null ? List.of() : List.copyOf(content);
        stopReason = stopReason == null ? StopReason.STOP : stopReason;
        usage = usage == null ? CanonicalUsage.EMPTY : usage;
    }
}
