package com.lynn.gateway.relay;

import java.io.IOException;
import java.net.http.HttpTimeoutException;

/** 上游响应没有完整送达（断流、读超时、200 流里报错、缺结束标记），算渠道故障。 */
public class UpstreamStreamException extends IOException {
    private final boolean clientInformed;

    public UpstreamStreamException(IOException cause) {
        super("upstream stream broken: " + cause.getMessage(), cause);
        this.clientInformed = false;
    }

    public UpstreamStreamException(String message, boolean clientInformed) {
        super(message);
        this.clientInformed = clientInformed;
    }

    /** 上游自己的错误事件是否已原样转给调用方；是的话网关不再补发错误。 */
    public boolean clientInformed() {
        return clientInformed;
    }

    /** 是不是因为等上游数据超时。 */
    public boolean timedOut() {
        return getCause() instanceof HttpTimeoutException;
    }
}
