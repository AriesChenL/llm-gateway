-- 1. 软降级感知路由（TTFT 慢渠道自动降权）配置扩展
alter table breaker_settings
    add column slow_routing_enabled   boolean not null default true,
    add column slow_ttft_threshold_ms int     not null default 5000 check (slow_ttft_threshold_ms >= 500),
    add column slow_window_size       int     not null default 20 check (slow_window_size >= 3),
    add column slow_minimum_calls     int     not null default 5 check (slow_minimum_calls >= 1),
    add column slow_degrade_seconds   int     not null default 120 check (slow_degrade_seconds >= 10);

-- 2. 内置告警 Webhook 通知渠道（支持飞书 / Slack / 企业微信 / Discord / 自定义签名 JSON）
create table alert_webhooks (
    id                    bigserial      primary key,
    name                  text           not null,
    provider              text           not null check (provider in ('generic', 'feishu', 'slack', 'wecom', 'discord')),
    url                   text           not null,
    secret                text, -- AES-GCM 加密存储（见 EncryptedStringConverter）
    events                jsonb          not null default '[]',
    low_balance_threshold numeric(20, 6) not null default 5.000000 check (low_balance_threshold >= 0),
    cooldown_seconds      int            not null default 300 check (cooldown_seconds >= 0),
    enabled               boolean        not null default true,
    last_triggered_at     timestamptz,
    last_status           int,
    last_error            text,
    created_at            timestamptz    not null default now(),
    updated_at            timestamptz    not null default now()
);
