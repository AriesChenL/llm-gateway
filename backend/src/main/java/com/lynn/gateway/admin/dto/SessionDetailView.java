package com.lynn.gateway.admin.dto;

import com.lynn.gateway.domain.RequestLog;
import com.lynn.gateway.domain.SessionSummary;
import java.util.List;

/** 单个 Session 的完整回溯视图：聚合摘要 + 按时间正序排列的各轮对话请求。 */
public record SessionDetailView(
        SessionSummary summary,
        List<RequestLog> turns,
        boolean truncated) {}
