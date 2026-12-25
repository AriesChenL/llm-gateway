-- 渠道协议新增 Kimi、通义千问、OpenRouter 与 TypeSafe（Jev 决策模型）
do $$
declare
    c record;
begin
    for c in
        select conname
        from pg_constraint
        where conrelid = 'channels'::regclass
          and contype = 'c'
          and pg_get_constraintdef(oid) ilike '%protocol%'
    loop
        execute format('alter table channels drop constraint %I', c.conname);
    end loop;
end $$;

alter table channels
    add constraint channels_protocol_check
    check (protocol in ('openai', 'openai_responses', 'anthropic', 'gemini', 'deepseek', 'glm', 'kimi', 'qwen', 'openrouter', 'typesafe'));
