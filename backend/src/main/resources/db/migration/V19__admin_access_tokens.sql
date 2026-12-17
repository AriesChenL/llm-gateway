-- 1. 给外部 Agent / CLI 签发的受控管理访问令牌（支持按 Scope 限权、过期时间、独立吊销与审计溯源）
create table admin_access_tokens (
    id           bigserial   primary key,
    name         text        not null,
    token_hash   text        not null unique,
    token_prefix text        not null,
    scopes       jsonb       not null default '["read"]',
    enabled      boolean     not null default true,
    expires_at   timestamptz,
    last_used_at timestamptz,
    created_at   timestamptz not null default now()
);

create index admin_access_tokens_hash_idx
    on admin_access_tokens (token_hash)
    where enabled = true;

-- 2. 审计日志补充操作者标识（master / cli:<name>）
alter table admin_audit_logs
    add column actor_name text;
