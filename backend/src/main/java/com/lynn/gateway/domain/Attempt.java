package com.lynn.gateway.domain;

/** 对某个渠道的一次尝试；status 为 0 表示连接失败。 */
public record Attempt(long channelId, int status, String error, long ms) {}
