-- 渠道级统一计费倍率（默认 1.0，允许 0 表示免费渠道）；移除用户级 group_ratio
alter table channels add column price_multiplier numeric(10, 4) not null default 1;
alter table users drop column if exists group_ratio;
