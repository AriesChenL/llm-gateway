-- 支持渠道级独立转发代理（可空，NULL 表示直连，100% 兼容现有渠道）
ALTER TABLE channels ADD COLUMN IF NOT EXISTS proxy_url TEXT;
