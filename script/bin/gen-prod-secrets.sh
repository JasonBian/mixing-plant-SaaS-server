#!/usr/bin/env bash
# 为生产部署生成随机 JWT 密钥、密码及前后端配套的两对 RSA-2048 密钥。
# 用法: bash script/bin/gen-prod-secrets.sh
set -euo pipefail

if ! command -v openssl >/dev/null 2>&1; then
  echo "缺少 openssl，请先安装后再运行。" >&2
  exit 1
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

strip_pem() {
  awk '!/^-----/' "$1" | tr -d '\n'
}

# 密钥对 1：前端加密请求（公钥） -> 后端解密请求（私钥）
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$TMP_DIR/req_priv.pem" 2>/dev/null
openssl rsa -pubout -in "$TMP_DIR/req_priv.pem" -out "$TMP_DIR/req_pub.pem" 2>/dev/null

# 密钥对 2：后端加密响应（公钥） -> 前端解密响应（私钥）
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$TMP_DIR/resp_priv.pem" 2>/dev/null
openssl rsa -pubout -in "$TMP_DIR/resp_priv.pem" -out "$TMP_DIR/resp_pub.pem" 2>/dev/null

JWT_SECRET="$(openssl rand -hex 32)"
DB_PASS="$(openssl rand -base64 24 | tr -d '/+=' | head -c 24)"
MYSQL_ROOT_PASS="$(openssl rand -base64 24 | tr -d '/+=' | head -c 24)"
REDIS_PASS="$(openssl rand -base64 24 | tr -d '/+=' | head -c 24)"
MINIO_PASS="$(openssl rand -base64 24 | tr -d '/+=' | head -c 24)"

REQ_PUB="$(strip_pem "$TMP_DIR/req_pub.pem")"
REQ_PRIV="$(strip_pem "$TMP_DIR/req_priv.pem")"
RESP_PUB="$(strip_pem "$TMP_DIR/resp_pub.pem")"
RESP_PRIV="$(strip_pem "$TMP_DIR/resp_priv.pem")"

cat <<EOF
# ================= 写入 script/docker/.env =================
DB_PASSWORD=${DB_PASS}
MYSQL_ROOT_PASSWORD=${MYSQL_ROOT_PASS}
REDIS_PASSWORD=${REDIS_PASS}
MINIO_ROOT_PASSWORD=${MINIO_PASS}
JWT_SECRET_KEY=${JWT_SECRET}
API_DECRYPT_PUBLIC_KEY=${RESP_PUB}
API_DECRYPT_PRIVATE_KEY=${REQ_PRIV}

# ================= 写入 mixing-plant-SaaS-ui/.env.production.local =================
VITE_APP_RSA_PUBLIC_KEY = '${REQ_PUB}'
VITE_APP_RSA_PRIVATE_KEY = '${RESP_PRIV}'
EOF
