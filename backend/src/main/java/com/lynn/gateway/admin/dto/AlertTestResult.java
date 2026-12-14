package com.lynn.gateway.admin.dto;

/** 手动测试告警 Webhook 的实时结果。 */
public record AlertTestResult(boolean ok, int statusCode, long latencyMs, String message) {}
