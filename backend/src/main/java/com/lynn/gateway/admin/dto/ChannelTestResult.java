package com.lynn.gateway.admin.dto;

/**
 * 渠道测试结果。
 *
 * @param ok            上游返回 2xx
 * @param status        上游状态码，连不上时为 0
 * @param upstreamModel 实际发给上游的模型名
 * @param message       上游返回内容或错误的前 500 个字符
 */
public record ChannelTestResult(boolean ok, int status, long latencyMs, String model, String upstreamModel,
                                String message) {}
