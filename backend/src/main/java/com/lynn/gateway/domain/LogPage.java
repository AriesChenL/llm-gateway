package com.lynn.gateway.domain;

import java.util.List;

/** 分页后的请求 trace 列表。 */
public record LogPage(List<RequestLog> items, long total, int page, int size) {}
