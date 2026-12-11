package com.lynn.gateway.domain;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** API Key 页的一行：Key 本身、所属用户、最近使用时间和近 24 小时用量。 */
public record ApiKeyOverview(long id, String name, String keyPrefix, boolean enabled, Integer rpmLimit,
                             OffsetDateTime createdAt, long userId, String userName, OffsetDateTime lastUsedAt,
                             long requests24h, BigDecimal cost24h) {}
