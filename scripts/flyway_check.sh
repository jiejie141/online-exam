#!/usr/bin/env bash
# 空库 Flyway 校验：从空库起服务，只让 Flyway 跑 V1–V5，再把结果和 schema.sql 比结构。
#
# 为什么有它：e2e.sh 是手工灌 schema.sql 的，它跑通了不代表 db/migration 的 V1–V5 能建出同样的库。
# 这个脚本不灌 schema.sql 进主库：先建一个空库 online_exam_flyway 让应用自己跑 Flyway，
# 再拿一份 schema.sql 建 online_exam_schema_ref 当参照，逐列逐索引 diff。
#
# 用法: bash scripts/flyway_check.sh
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PORT="${PORT:-8098}"
DB="online_exam_flyway"
REF="online_exam_schema_ref"
BASE="http://127.0.0.1:${PORT}"
TARGET_DIR="${TARGET_DIR:-target}"
APP_LOG="${TARGET_DIR}/flyway-app.log"
ACTUAL="${TARGET_DIR}/flyway-shape-actual.txt"
EXPECTED="${TARGET_DIR}/flyway-shape-expected.txt"
DIFF="${TARGET_DIR}/flyway-shape.diff"

cd "$ROOT"
mkdir -p "$TARGET_DIR"
export EXAM_JWT_SECRET="${EXAM_JWT_SECRET:-flyway-only-local-secret-not-for-production-0123456789abcdef}"

echo "== 1/5 起依赖 =="
docker compose up -d || exit 1

echo "== 2/5 等 MySQL 就绪 =="
MYSQL_READY=0
for i in $(seq 1 40); do
  if docker exec exam-mysql mysqladmin -h 127.0.0.1 -uroot -proot ping --silent >/dev/null 2>&1; then
    echo "MySQL ready after ${i} checks (TCP 可查)"
    MYSQL_READY=1
    break
  fi
  sleep 2
done
if [ "$MYSQL_READY" -ne 1 ]; then
  echo "!! MySQL 80 秒内没就绪"
  docker compose ps || true
  docker compose logs --tail 40 mysql || true
  exit 1
fi

echo "== 3/5 建空库 online_exam_flyway =="
docker exec exam-mysql mysql -uroot -proot -e \
  "DROP DATABASE IF EXISTS ${DB}; CREATE DATABASE ${DB} DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;" \
  || { echo "!! 建空库失败"; exit 1; }
EMPTY_TABLES=$(docker exec exam-mysql mysql -N -B -uroot -proot -e \
  "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='${DB}'")
if [ "$EMPTY_TABLES" != "0" ]; then
  echo "!! ${DB} 不是空库（有 ${EMPTY_TABLES} 张表），Flyway 验证无意义"
  exit 1
fi
echo "确认 ${DB} 为空库"

echo "== 4/5 从空库起应用（只跑 Flyway）=="
EXAM_DB_URL="jdbc:mysql://127.0.0.1:3306/${DB}?useUnicode=true&characterEncoding=utf8&useSSL=false&serverTimezone=Asia/Shanghai&allowPublicKeyRetrieval=true" \
  mvn -B spring-boot:run -e -Dspring-boot.run.arguments="--server.port=${PORT}" > "$APP_LOG" 2>&1 &
APP_PID=$!
cleanup_app() {
  kill "$APP_PID" 2>/dev/null || true
  if command -v powershell.exe >/dev/null 2>&1; then
    powershell.exe -NoProfile -Command "Get-NetTCPConnection -LocalPort ${PORT} -State Listen -ErrorAction SilentlyContinue | ForEach-Object { Stop-Process -Id \$_.OwningProcess -Force -ErrorAction SilentlyContinue }" >/dev/null 2>&1 || true
  fi
}
trap cleanup_app EXIT

for i in $(seq 1 150); do
  if curl -s -f "${BASE}/actuator/health" > /dev/null 2>&1; then
    echo "app ready after ${i} checks"
    break
  fi
  sleep 2
done
if ! curl -s -f "${BASE}/actuator/health" > /dev/null 2>&1; then
  echo "!! 服务没起来，日志尾部："
  tail -60 "$APP_LOG"
  exit 1
fi

HIST_OK=$(docker exec exam-mysql mysql -N -B -uroot -proot -e \
  "SELECT COUNT(*) FROM ${DB}.flyway_schema_history WHERE success=1")
HIST_VERSIONS=$(docker exec exam-mysql mysql -N -B -uroot -proot -e \
  "SELECT GROUP_CONCAT(version ORDER BY installed_rank) FROM ${DB}.flyway_schema_history")
TABLES_AFTER=$(docker exec exam-mysql mysql -N -B -uroot -proot -e \
  "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='${DB}' AND TABLE_NAME <> 'flyway_schema_history'")
echo "flyway_schema_history success=${HIST_OK} versions=${HIST_VERSIONS} tables=${TABLES_AFTER}"
if [ "$HIST_OK" != "5" ] || [ "$HIST_VERSIONS" != "1,2,3,4,5" ] || [ "$TABLES_AFTER" != "6" ]; then
  echo "!! Flyway 结果不对：应 5 条 success 的 V1–V5 和 6 张业务表"
  exit 1
fi

echo "== 5/5 与 schema.sql 的结构比对 =="
sed "s/online_exam/${REF}/g" src/main/resources/db/schema.sql | \
  docker exec -i exam-mysql mysql -uroot -proot --default-character-set=utf8mb4 \
  || { echo "!! 参照库 schema.sql 灌入失败"; exit 1; }

shape() {
  docker exec exam-mysql mysql -N -B -uroot -proot --default-character-set=utf8mb4 -e "
SELECT 'COLUMN', TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COALESCE(COLUMN_DEFAULT, '<NULL>'), COLUMN_KEY, EXTRA, COLUMN_COMMENT, ORDINAL_POSITION
FROM information_schema.COLUMNS
WHERE TABLE_SCHEMA = '$1' AND TABLE_NAME <> 'flyway_schema_history'
ORDER BY TABLE_NAME, ORDINAL_POSITION;
SELECT 'INDEX', TABLE_NAME, INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME
FROM information_schema.STATISTICS
WHERE TABLE_SCHEMA = '$1' AND TABLE_NAME <> 'flyway_schema_history'
ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX;
SELECT 'TABLE', TABLE_NAME, ENGINE, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = '$1' AND TABLE_NAME <> 'flyway_schema_history'
ORDER BY TABLE_NAME;"
}

shape "${DB}" > "$ACTUAL"
shape "${REF}" > "$EXPECTED"
if diff -u "$EXPECTED" "$ACTUAL" > "$DIFF"; then
  echo "结构一致：Flyway V1–V5 建出来的库 == schema.sql（${ACTUAL} / ${EXPECTED}）"
  exit 0
else
  echo "!! 结构不一致（diff 已写入 ${DIFF}），前 80 行："
  head -80 "$DIFF"
  exit 1
fi
