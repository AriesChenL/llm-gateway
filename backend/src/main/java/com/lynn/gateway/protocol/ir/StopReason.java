package com.lynn.gateway.protocol.ir;

/** 内部统一结束原因。 */
public enum StopReason {
    STOP,
    LENGTH,
    TOOL_CALLS,
    CONTENT_FILTER,
    OTHER
}
