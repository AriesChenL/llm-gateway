-- 放开渠道协议约束，支持五大厂商一等公民原生协议（不改动任何现有演示渠道和历史 Trace）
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
    check (protocol in ('openai', 'anthropic', 'gemini', 'deepseek', 'glm'));
