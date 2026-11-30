#!/usr/bin/env bash
# 启动前将前端「第三方」依赖下载到 frontend/common/js/vendor/
# 本脚本只写入 VENDOR_DIR，不会往 frontend/common/js/ 根目录下放第三方库
# 部署目录非 /var/www/bond_assistant 时：VENDOR_DIR=/你的路径/frontend/common/js/vendor bash download_vendor_js.sh
# 保持 LF 换行，否则 ExecStartPre 可能 status=126。若 "cannot execute: required file not found"：sed -i 's/\r$//' download_vendor_js.sh

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
echo "[vendor] Checking frontend/common/js/vendor/ ..."
VENDOR_DIR="${VENDOR_DIR:-${ROOT}/frontend/common/js/vendor}"

# curl：PATH 或 /usr/bin、/usr/local/bin，找不到则退出
CURL=""
command -v curl >/dev/null 2>&1 && CURL=$(command -v curl)
[ -z "$CURL" ] && [ -x /usr/bin/curl ] && CURL=/usr/bin/curl
[ -z "$CURL" ] && [ -x /usr/local/bin/curl ] && CURL=/usr/local/bin/curl
[ -z "$CURL" ] && { echo "[vendor] ERROR: curl not found." >&2; exit 1; }

mkdir -p "$VENDOR_DIR/font-awesome/css" "$VENDOR_DIR/font-awesome/webfonts"
[ -w "$VENDOR_DIR" ] || { echo "[vendor] ERROR: not writable: $VENDOR_DIR" >&2; exit 1; }

OPTS="-sL -f --connect-timeout 15 --max-time 120"
need() { [ ! -f "$VENDOR_DIR/$1" ] || [ "$(wc -c < "$VENDOR_DIR/$1")" -lt "$2" ]; }
is_bad_file() {
  local fp="$1"
  [ ! -f "$fp" ] && return 0
  # 典型失败：下载到 HTML 404/网关页（多为 <html> 开头）
  local head
  head="$("$CURL" -sL "file://$fp" | head -c 200 2>/dev/null || true)"
  echo "$head" | grep -qiE "<!doctype html|<html|404 Not Found|Access Denied|Bad Gateway" && return 0
  return 1
}
dl_try() {
  local out="$1"; shift
  local min_bytes="$1"; shift
  local tmp="$VENDOR_DIR/$out.tmp"
  local ok=""
  for url in "$@"; do
    echo "Downloading $out from $url ..."
    if "$CURL" $OPTS -o "$tmp" "$url"; then
      local sz
      sz="$(wc -c < "$tmp" 2>/dev/null || echo 0)"
      if [ "$sz" -ge "$min_bytes" ] && ! is_bad_file "$tmp"; then
        mv -f "$tmp" "$VENDOR_DIR/$out"
        echo "  OK $out ($sz bytes)"
        ok="1"
        break
      fi
      echo "  WARN $out invalid content/size ($sz bytes), try next mirror"
    else
      echo "  WARN $out download failed, try next mirror"
    fi
  done
  rm -f "$tmp" >/dev/null 2>&1 || true
  [ -n "$ok" ] || { echo "[vendor] ERROR: failed to download $out" >&2; return 1; }
  return 0
}
dl() {
  local out="$1"; local url="$2"
  dl_try "$out" 1024 "$url"
}

# JS
need "bootstrap.bundle.min.js" 50000  && dl_try "bootstrap.bundle.min.js" 50000 \
  "https://cdn.bootcdn.net/ajax/libs/twitter-bootstrap/5.3.0/js/bootstrap.bundle.min.js" \
  "https://cdn.jsdelivr.net/npm/bootstrap@5.3.0/dist/js/bootstrap.bundle.min.js"

# CSS
need "bootstrap.min.css" 100000 && dl_try "bootstrap.min.css" 100000 \
  "https://cdn.bootcdn.net/ajax/libs/twitter-bootstrap/5.3.0/css/bootstrap.min.css" \
  "https://cdn.jsdelivr.net/npm/bootstrap@5.3.0/dist/css/bootstrap.min.css"

# Font-Awesome
need "font-awesome/css/all.min.css" 80000 && dl "font-awesome/css/all.min.css" \
  "https://cdn.bootcdn.net/ajax/libs/font-awesome/6.4.0/css/all.min.css" \
  "https://cdn.jsdelivr.net/npm/@fortawesome/fontawesome-free@6.4.0/css/all.min.css"
need "font-awesome/webfonts/fa-solid-900.woff2" 100000   && dl "font-awesome/webfonts/fa-solid-900.woff2"   "https://cdn.bootcdn.net/ajax/libs/font-awesome/6.4.0/webfonts/fa-solid-900.woff2"
need "font-awesome/webfonts/fa-regular-400.woff2" 20000 && dl "font-awesome/webfonts/fa-regular-400.woff2" "https://cdn.bootcdn.net/ajax/libs/font-awesome/6.4.0/webfonts/fa-regular-400.woff2"
need "font-awesome/webfonts/fa-brands-400.woff2" 100000  && dl "font-awesome/webfonts/fa-brands-400.woff2"  "https://cdn.bootcdn.net/ajax/libs/font-awesome/6.4.0/webfonts/fa-brands-400.woff2"

echo "frontend/common/js/vendor check done."
