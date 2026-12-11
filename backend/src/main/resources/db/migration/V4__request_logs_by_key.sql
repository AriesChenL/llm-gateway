-- API Key 页要查每个 Key 的最近使用时间和近 24 小时用量
create index request_logs_key_idx on request_logs (api_key_id, created_at);
