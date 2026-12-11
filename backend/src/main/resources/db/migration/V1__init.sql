create table users (
    id          bigserial primary key,
    name        text        not null,
    balance     numeric(20, 6) not null default 0,
    group_ratio numeric(10, 4) not null default 1,
    created_at  timestamptz not null default now()
);

create table api_keys (
    id         bigserial primary key,
    user_id    bigint      not null references users (id),
    key_hash   text        not null unique, -- sha256 hex of the full key
    name       text,
    enabled    boolean     not null default true,
    created_at timestamptz not null default now()
);

create table channels (
    id         bigserial primary key,
    name       text    not null,
    protocol   text    not null check (protocol in ('openai', 'anthropic')),
    base_url   text    not null,
    api_key    text    not null, -- AES-GCM encrypted, see SecretBox
    models     text[]  not null, -- client-facing model names
    model_map  jsonb   not null default '{}', -- client model -> upstream model
    priority   int     not null default 0, -- higher is tried first
    weight     int     not null default 1 check (weight > 0),
    enabled    boolean not null default true
);
create index channels_models_idx on channels using gin (models);

create table request_logs (
    trace_id           uuid primary key,
    created_at         timestamptz not null default now(),
    user_id            bigint      not null,
    api_key_id         bigint      not null,
    protocol           text        not null,
    model              text        not null,
    stream             boolean     not null,
    channel_id         bigint,
    upstream_model     text,
    status_code        int,
    error              text,
    attempts           jsonb       not null default '[]', -- every channel tried, in order
    ttft_ms            int,
    duration_ms        int         not null,
    input_tokens       bigint      not null default 0, -- excludes cache read/write
    output_tokens      bigint      not null default 0,
    cache_read_tokens  bigint      not null default 0,
    cache_write_tokens bigint      not null default 0
);
create index request_logs_created_idx on request_logs (created_at);
create index request_logs_user_idx on request_logs (user_id, created_at);
