-- 管理员操作审计日志：记录后台所有写操作及脱敏前后快照，支持按资源类型、操作与时间范围检索
create table admin_audit_logs (
    id            bigserial   primary key,
    created_at    timestamptz not null default now(),
    action        text        not null,
    resource_type text        not null,
    resource_id   text,
    summary       text        not null,
    before_state  jsonb,
    after_state   jsonb,
    actor_ip      text
);

create index admin_audit_logs_created_idx on admin_audit_logs (created_at desc);
create index admin_audit_logs_resource_idx on admin_audit_logs (resource_type, created_at desc);
create index admin_audit_logs_action_idx on admin_audit_logs (action, created_at desc);
