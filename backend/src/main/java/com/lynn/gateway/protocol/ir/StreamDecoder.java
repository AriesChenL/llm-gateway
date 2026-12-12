package com.lynn.gateway.protocol.ir;

import java.util.List;
import tools.jackson.databind.JsonNode;

/** 有状态上游流式解码器：把上游逐帧 SSE JSON 转成网关内部统一流事件。 */
public interface StreamDecoder {

    List<CanonicalStreamEvent> decode(JsonNode event);

    default List<CanonicalStreamEvent> finish() {
        return List.of();
    }
}
