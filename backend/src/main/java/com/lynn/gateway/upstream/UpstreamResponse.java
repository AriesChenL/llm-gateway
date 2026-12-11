package com.lynn.gateway.upstream;

import java.io.InputStream;
import java.net.http.HttpHeaders;

/** 上游的响应：状态码、响应头和尚未读取的响应体（已经带空闲超时保护）。 */
public record UpstreamResponse(int status, HttpHeaders headers, InputStream body) {

    public String header(String name) {
        return headers.firstValue(name).orElse(null);
    }
}
