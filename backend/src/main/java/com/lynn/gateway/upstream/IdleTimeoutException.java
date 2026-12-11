package com.lynn.gateway.upstream;

import java.net.http.HttpTimeoutException;
import java.time.Duration;

/** 读上游响应体时，等下一段数据超过了 {@code gateway.upstream.idle-timeout}。 */
public class IdleTimeoutException extends HttpTimeoutException {
    public IdleTimeoutException(Duration timeout) {
        super("no data from upstream for " + timeout.toSeconds() + "s");
    }
}
