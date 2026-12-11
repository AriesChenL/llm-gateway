-- 每个 API Key 每分钟最多多少次请求；为空表示不限
alter table api_keys add column rpm_limit int check (rpm_limit > 0);
