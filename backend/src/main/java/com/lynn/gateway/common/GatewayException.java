package com.lynn.gateway.common;

/**
 * 无法处理的请求，带 HTTP 状态码和调用方可据此处理的错误类型。
 * 转发入口按调用方的协议格式返回它，管理接口按 JSON 返回。
 */
public class GatewayException extends RuntimeException {
    private final int status;
    private final String type;

    public GatewayException(int status, String type, String message) {
        super(message);
        this.status = status;
        this.type = type;
    }

    public static GatewayException badRequest(String message) {
        return new GatewayException(400, "invalid_request_error", message);
    }

    public static GatewayException notFound(String message) {
        return new GatewayException(404, "not_found", message);
    }

    public int status() {
        return status;
    }

    public String type() {
        return type;
    }
}
