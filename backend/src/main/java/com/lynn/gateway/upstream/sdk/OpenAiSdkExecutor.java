package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.protocol.Protocol;
import com.lynn.gateway.upstream.UpstreamProperties;
import org.springframework.stereotype.Component;

/** OpenAI 官方 Java SDK（{@code com.openai:openai-java}）执行器。 */
@Component
public class OpenAiSdkExecutor extends AbstractOpenAiSdkExecutor {

    public OpenAiSdkExecutor(UpstreamProperties properties) {
        super(properties);
    }

    @Override
    public Protocol protocol() {
        return Protocol.OPENAI;
    }
}
