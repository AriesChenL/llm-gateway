package com.lynn.gateway.relay;

import java.io.IOException;
import java.net.http.HttpTimeoutException;

/** 读取上游响应时出错（上游断流、读超时），算渠道故障。 */
public class UpstreamStreamException extends IOException {
    public UpstreamStreamException(IOException cause) {
        super("upstream stream broken: " + cause.getMessage(), cause);
    }

    /** 是不是因为等上游数据超时。 */
    public boolean timedOut() {
        return getCause() instanceof HttpTimeoutException;
    }
}
