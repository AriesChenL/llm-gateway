package com.lynn.gateway.relay;

import java.io.IOException;

/** 往调用方写响应时出错，通常是调用方断开了连接；不算渠道故障。 */
public class ClientDisconnectedException extends IOException {
    public ClientDisconnectedException(IOException cause) {
        super("client disconnected: " + cause.getMessage(), cause);
    }
}
