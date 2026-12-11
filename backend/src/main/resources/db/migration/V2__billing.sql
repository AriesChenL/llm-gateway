-- USD per 1M tokens, keyed by the client-facing model name
create table models (
    name              text primary key,
    input_price       numeric(20, 6) not null check (input_price >= 0),
    output_price      numeric(20, 6) not null check (output_price >= 0),
    cache_read_price  numeric(20, 6) not null check (cache_read_price >= 0),
    cache_write_price numeric(20, 6) not null check (cache_write_price >= 0)
);

-- 10 decimals so a single cheap token still costs something
alter table users alter column balance type numeric(24, 10);
alter table request_logs add column cost numeric(24, 10) not null default 0;
alter table api_keys add column key_prefix text not null default '';
