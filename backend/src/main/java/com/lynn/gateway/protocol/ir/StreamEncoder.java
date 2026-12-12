package com.lynn.gateway.protocol.ir;

import java.util.List;

/** 有状态入口流式编码器：把网关内部统一流事件序列化为调用方协议的 SSE 帧（每条以双换行结尾）。 */
public interface StreamEncoder {

    List<String> encode(CanonicalStreamEvent event);

    /** 上游流结束时补齐尚未发送的收尾帧（如 OpenAI 的 [DONE]、Anthropic 的 message_stop）。 */
    List<String> finish();
}
