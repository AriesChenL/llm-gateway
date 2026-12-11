package com.lynn.gateway.domain;

/** 从调用方请求里解析出的有效 API Key。 */
public record ApiKey(long id, long userId) {}
