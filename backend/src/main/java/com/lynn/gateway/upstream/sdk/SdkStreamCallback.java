package com.lynn.gateway.upstream.sdk;

import com.lynn.gateway.protocol.ir.CanonicalStreamEvent;
import java.io.IOException;

/** 厂商官方 SDK 实时流式输出回调：逐帧推送内部统一流事件，不整包缓存。 */
@FunctionalInterface
public interface SdkStreamCallback {

    void onEvent(CanonicalStreamEvent event) throws IOException;
}
