-- ===========================================================================
-- V5：给用户表增加 token_version 世代号，用于主动吊销已签发的 JWT
-- （停用账号 / 改密 / 踢下线时自增，过滤器回查比对不一致直接返回 401）。
--
-- 必须写成幂等迁移（与 V2/V3/V4 同理）：
--   e2e.sh 会先灌最新 schema.sql（已含 token_version），再起应用；
--   Flyway 的 baseline-on-migrate 只认「库非空」就标成 V1 并往下跑 V2–V5，
--   裸写 ALTER TABLE ADD COLUMN 会直接报 Duplicate column name 'token_version' 启动失败。
-- ===========================================================================

SET @db = DATABASE();
SET @c = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'exam_user' AND COLUMN_NAME = 'token_version'
);
SET @ddl = IF(
  @c = 0,
  'ALTER TABLE exam_user ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT ''令牌世代号，自增后旧 JWT 失效'' AFTER status',
  'SELECT ''token_version 已存在，跳过'' AS skipped'
);
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
