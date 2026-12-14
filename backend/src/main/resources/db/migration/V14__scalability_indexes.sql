-- 扩展性索引优化：加速 Trace 请求快照分批清理与统计（避免大表全表扫描）
create index request_logs_preview_created_idx on request_logs (created_at)
    where request_preview is not null;

-- 仅索引已启用告警通道，加速后台缓存刷新
create index alert_webhooks_enabled_idx on alert_webhooks (id)
    where enabled = true;
