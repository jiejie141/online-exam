-- 给用户表增加 token_version 世代号，用于主动吊销已签发的 JWT
-- （停用账号 / 改密 / 踢下线时自增，过滤器回查比对不一致直接返回 401）。
ALTER TABLE exam_user
  ADD COLUMN token_version INT NOT NULL DEFAULT 0 COMMENT '令牌世代号，自增后旧 JWT 失效' AFTER status;
