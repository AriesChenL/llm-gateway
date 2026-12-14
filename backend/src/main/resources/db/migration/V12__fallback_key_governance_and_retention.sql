-- 1. 模型跨模型降级链（有序对外模型名数组）
alter table models
    add column fallback_models jsonb not null default '[]';

-- 2. API Key 细粒度治理：TPM 限流、周期预算与超限降级模型、允许模型白名单、过期时间
alter table api_keys
    add column tpm_limit             int check (tpm_limit is null or tpm_limit > 0),
    add column budget_usd            numeric(20, 6) check (budget_usd is null or budget_usd > 0),
    add column budget_period         text check (budget_period is null or budget_period in ('daily', 'weekly', 'monthly', 'total')),
    add column budget_fallback_model text,
    add column allowed_models        jsonb not null default '[]',
    add column expires_at            timestamptz;

-- 3. Trace 记录扩展：触发降级时的原始模型名、降级原因（model_fallback / budget_fallback）、客户端工具来源
alter table request_logs
    add column fallback_from_model text,
    add column fallback_reason     text,
    add column client_app          text;

create index request_logs_client_idx on request_logs (client_app, created_at)
    where client_app is not null;

-- 4. Trace 日志两级自动留存与清理配置（单例行，id = 1）
create table trace_retention_settings (
    id                     smallint primary key check (id = 1),
    preview_retention_days int check (preview_retention_days is null or preview_retention_days > 0),
    log_retention_days     int check (log_retention_days is null or log_retention_days > 0),
    auto_cleanup_enabled   boolean     not null default true,
    last_cleanup_at        timestamptz,
    last_previews_cleared  bigint      not null default 0,
    last_logs_deleted      bigint      not null default 0,
    updated_at             timestamptz not null default now()
);

insert into trace_retention_settings (id, preview_retention_days, log_retention_days, auto_cleanup_enabled)
values (1, 7, 90, true);
