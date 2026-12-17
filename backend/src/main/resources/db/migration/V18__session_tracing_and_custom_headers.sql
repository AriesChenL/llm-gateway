-- 1. Trace 扩展：自定义 Session ID 归类、自定义扩展 Header 标签、响应预览（支持 ReAct Agent 全会话回溯）
alter table request_logs
    add column session_id       text,
    add column custom_headers   jsonb,
    add column response_preview text;

create index request_logs_session_idx
    on request_logs (session_id, created_at desc)
    where session_id is not null;

-- 2. 自定义请求头与 Session 归类全局配置（单例行，id = 1）
create table trace_header_settings (
    id                       smallint primary key check (id = 1),
    session_headers          jsonb       not null default '["X-Session-Id","X-Conversation-Id"]',
    tag_prefix               text        not null default 'X-Tag-',
    extra_headers            jsonb       not null default '[]',
    session_affinity_enabled boolean     not null default true,
    updated_at               timestamptz not null default now()
);

insert into trace_header_settings (id, session_headers, tag_prefix, extra_headers, session_affinity_enabled)
values (1, '["X-Session-Id","X-Conversation-Id"]'::jsonb, 'X-Tag-', '[]'::jsonb, true);
