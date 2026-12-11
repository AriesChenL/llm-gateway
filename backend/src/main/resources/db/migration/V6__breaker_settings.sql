-- 后台保存的熔断配置，全局只有一行；没有这一行时用 application.yml 里的默认值
create table breaker_settings (
    id                           int primary key default 1 check (id = 1),
    window_size                  int  not null check (window_size between 1 and 1000),
    minimum_calls                int  not null check (minimum_calls >= 1 and minimum_calls <= window_size),
    failure_rate_threshold       real not null check (failure_rate_threshold > 0 and failure_rate_threshold <= 100),
    open_seconds                 int  not null check (open_seconds > 0),
    half_open_calls              int  not null check (half_open_calls >= 1),
    auth_failure_enabled         boolean not null,
    auth_failure_open_seconds    int  not null check (auth_failure_open_seconds > 0),
    quota_exhausted_enabled      boolean not null,
    quota_exhausted_open_seconds int  not null check (quota_exhausted_open_seconds > 0),
    retry_after_enabled          boolean not null,
    retry_after_max_seconds      int  not null check (retry_after_max_seconds > 0),
    updated_at                   timestamptz not null default now()
);

-- 后台添加的熔断规则：上游返回这些状态码、或错误内容包含关键词时熔断多久；两者都填时要同时满足
create table breaker_rules (
    id           bigserial primary key,
    name         varchar(100) not null,
    status_codes int[] not null default '{}',
    keyword      varchar(200),
    open_seconds int not null check (open_seconds > 0),
    enabled      boolean not null default true,
    created_at   timestamptz not null default now(),
    check (cardinality(status_codes) > 0 or keyword is not null)
);
