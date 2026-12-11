-- 对外模型目录：models 表的每一行是一个统一的对外模型名；价格可以先不填，未定价的模型调用会被拒绝
alter table models
    alter column input_price drop not null,
    alter column output_price drop not null,
    alter column cache_read_price drop not null,
    alter column cache_write_price drop not null;

-- 客户端别名：调用方用别名请求时按统一名处理；别名作主键，保证全局唯一
create table model_aliases (
    alias text primary key,
    model text not null references models (name) on delete cascade
);
create index model_aliases_model_idx on model_aliases (model);

-- 渠道提供哪些对外模型，以及每个模型在该渠道上游叫什么
create table channel_models (
    channel_id     bigint not null references channels (id) on delete cascade,
    model          text   not null references models (name),
    upstream_model text   not null,
    primary key (channel_id, model)
);
create index channel_models_model_idx on channel_models (model);

-- 迁移原来写在渠道上的模型列表和映射；目录里还没有的模型先以「未定价」加进去
insert into models (name) select distinct unnest(models) from channels on conflict (name) do nothing;
insert into channel_models (channel_id, model, upstream_model)
select c.id, m, coalesce(c.model_map ->> m, m) from channels c, unnest(c.models) m;
alter table channels drop column models, drop column model_map;

-- 调用方实际发来的模型名（用了别名时和 model 不同）
alter table request_logs add column requested_model text;
