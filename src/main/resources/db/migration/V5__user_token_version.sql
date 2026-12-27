-- 给用户表增加 token_version 世代号，用于主动吊销已签发的 JWT
-- （停用账号 / 改密 / 踢下线时自增，过滤器回查比对不一致直接返回 401）。
--
-- 幂等：MySQL 没有 ADD COLUMN IF NOT EXISTS，用 information_schema 先查。
-- 理由同 V2/V4 —— baseline-on-migrate 只看库是不是空的：按新版 schema.sql
-- 灌过表的老库会被 baseline 成 1，接着跑到 V5 时列已经在了，不查会直接
-- ERROR 1060 Duplicate column name 'token_version' 起不来（e2e 实测踩中）。
SET @db = DATABASE();

SET @c = (SELECT COUNT(*) FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA=@db AND TABLE_NAME='exam_user' AND COLUMN_NAME='token_version');
SET @ddl = IF(@c=0,
  'ALTER TABLE exam_user ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT ''令牌世代号，自增后旧 JWT 失效'' AFTER status',
  'SELECT ''token_version 已存在，跳过'' AS skipped');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;
