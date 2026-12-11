package com.lynn.gateway.domain;

/**
 * 从调用方请求里解析出的有效 API Key。
 *
 * @param rpmLimit 每分钟最多多少次请求，null 表示不限
 */
public record ApiKey(long id, long userId, Integer rpmLimit) {}
