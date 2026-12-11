-- 单位：美元 / 百万 token，按对外模型名区分
create table models (
    name              text primary key,
    input_price       numeric(20, 6) not null check (input_price >= 0),
    output_price      numeric(20, 6) not null check (output_price >= 0),
    cache_read_price  numeric(20, 6) not null check (cache_read_price >= 0),
    cache_write_price numeric(20, 6) not null check (cache_write_price >= 0)
);

-- 保留 10 位小数，单个便宜 token 的费用也不会被舍成 0
alter table users alter column balance type numeric(24, 10);
alter table request_logs add column cost numeric(24, 10) not null default 0;
alter table api_keys add column key_prefix text not null default '';
