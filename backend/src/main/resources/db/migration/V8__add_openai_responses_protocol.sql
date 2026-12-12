-- 放开渠道协议约束，新增 OpenAI Responses API（openai_responses）一等公民协议（不改动任何现有演示渠道和历史 Trace）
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
    check (protocol in ('openai', 'openai_responses', 'anthropic', 'gemini', 'deepseek', 'glm'));
