-- Trace 缓存前缀诊断字段：用于排查 Prompt Cache 命中/失效原因（确认前缀与上游请求体是否变化）
alter table request_logs
    add column system_hash     text,
    add column prefix_hash     text,
    add column message_count   int,
    add column request_preview text;

create index request_logs_prefix_idx on request_logs (prefix_hash, created_at)
    where prefix_hash is not null;
