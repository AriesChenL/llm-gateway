-- 默认认出 Claude Code 与 Codex 自带的会话头；管理员改过配置的不动
update trace_header_settings
set session_headers = '["X-Session-Id","X-Conversation-Id","X-Claude-Code-Session-Id","Session-Id"]'::jsonb
where id = 1 and session_headers = '["X-Session-Id","X-Conversation-Id"]'::jsonb;
