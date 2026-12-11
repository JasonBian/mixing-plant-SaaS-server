#!/usr/bin/env bash
# MySQL 生产库每日逻辑备份脚本（含 gzip 压缩与过期清理）。
# 建议配置 crontab，例如每日凌晨 02:30 执行：
#   30 2 * * * BACKUP_DIR=/docker/backups/mysql DB_CONTAINER=mes-mysql DB_NAME=ry-vue DB_USER=root DB_PASSWORD='***' /path/to/backup-mysql.sh
#
# 恢复演练命令：
#   gunzip -c /docker/backups/mysql/ry-vue_YYYYMMDD_HHMMSS.sql.gz | docker exec -i mes-mysql mysql -u root -p"$DB_PASSWORD" ry-vue
set -euo pipefail

BACKUP_DIR="${BACKUP_DIR:-/docker/backups/mysql}"
DB_CONTAINER="${DB_CONTAINER:-mes-mysql}"
DB_NAME="${DB_NAME:-ry-vue}"
DB_USER="${DB_USER:-root}"
DB_PASSWORD="${DB_PASSWORD:?请设置 DB_PASSWORD 环境变量}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"

mkdir -p "$BACKUP_DIR"
STAMP="$(date +%Y%m%d_%H%M%S)"
OUT_FILE="${BACKUP_DIR}/${DB_NAME}_${STAMP}.sql.gz"

docker exec -e MYSQL_PWD="$DB_PASSWORD" "$DB_CONTAINER" \
  mysqldump -u "$DB_USER" \
    --single-transaction \
    --routines \
    --triggers \
    --events \
    --hex-blob \
    --set-gtid-purged=OFF \
    "$DB_NAME" | gzip -9 > "$OUT_FILE"

if [ ! -s "$OUT_FILE" ]; then
  echo "备份文件为空，请检查数据库连通性与凭据: $OUT_FILE" >&2
  rm -f "$OUT_FILE"
  exit 1
fi

find "$BACKUP_DIR" -type f -name "${DB_NAME}_*.sql.gz" -mtime +"$RETENTION_DAYS" -delete
echo "备份完成: $OUT_FILE"
