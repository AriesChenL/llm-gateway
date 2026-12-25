-- 1. Key 花费日账本（UTC 自然日）：预算只读这张表，请求日志可以放心清理
create table api_key_daily_costs (
    api_key_id bigint          not null,
    day        date            not null,
    cost       numeric(24, 10) not null default 0,
    primary key (api_key_id, day)
);

insert into api_key_daily_costs (api_key_id, day, cost)
select api_key_id, (created_at at time zone 'UTC')::date, sum(cost)
from request_logs
where cost > 0 and api_key_id > 0
group by 1, 2;

-- 2. 上游没给完整用量、按文本长度估算计费的请求
alter table request_logs add column usage_estimated boolean not null default false;

-- 3. 清理条件已包含响应快照，旧的部分索引用不上
drop index request_logs_preview_created_idx;
create index request_logs_preview_created_idx on request_logs (created_at)
    where request_preview is not null or response_preview is not null;
