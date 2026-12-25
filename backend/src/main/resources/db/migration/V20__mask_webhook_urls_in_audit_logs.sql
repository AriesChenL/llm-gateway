-- 旧审计记录里存有完整的 Webhook 地址，拿到即可冒充发消息，统一抹掉
update admin_audit_logs
set before_state = case when before_state ? 'url' then jsonb_set(before_state, '{url}', '"***"') else before_state end,
    after_state  = case when after_state ? 'url' then jsonb_set(after_state, '{url}', '"***"') else after_state end
where resource_type = 'alert_webhook';
