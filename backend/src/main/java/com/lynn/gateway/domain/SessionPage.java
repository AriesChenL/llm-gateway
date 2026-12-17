package com.lynn.gateway.domain;

import java.util.List;

/** 会话聚合分页结果。 */
public record SessionPage(List<SessionSummary> items, long total, int page, int size) {}
