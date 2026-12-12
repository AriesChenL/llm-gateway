package com.lynn.gateway.protocol;

import com.lynn.gateway.protocol.ir.CanonicalRequest;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

/** OpenAI Chat Completions 协议适配器。 */
@Component
public class OpenAiChatAdapter extends AbstractOpenAiChatAdapter {

    @Override
    public Protocol protocol() {
        return Protocol.OPENAI;
    }

    @Override
    public boolean supportsIngress() {
        return true;
    }

    @Override
    public String path() {
        return "/v1/chat/completions";
    }

    /** 流式响应只有显式要求才返回用量；没有用量就既没法计费也没法记录 token。 */
    @Override
    public void prepare(ObjectNode body, boolean stream) {
        enableStreamUsage(body, stream);
    }

    @Override
    public ObjectNode buildPlaygroundRequest(CanonicalRequest request, boolean enablePromptCaching) {
        ObjectNode body = encodeRequest(request);
        body.put("stream", request.stream());
        return body;
    }
}
