package com.lynn.gateway.breaker;

import java.time.Duration;

/**
 * 一条规则做出的熔断决定。
 *
 * @param openFor 熔断多久，到期后进入半开状态放一个请求试探
 * @param reason  给管理员看的原因
 */
public record Trip(Duration openFor, String reason) {}
