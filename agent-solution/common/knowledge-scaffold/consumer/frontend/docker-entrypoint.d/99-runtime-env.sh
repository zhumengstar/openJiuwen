#!/bin/sh
set -eu

replace_placeholder_in_file() {
  file="$1"
  placeholder="$2"
  value="$3"
  escaped_value="$(printf '%s' "$value" | sed -e 's/[\\&@]/\\&/g')"

  if [ -f "$file" ]; then
    sed -i "s@${placeholder}@${escaped_value}@g" "$file"
  fi
}

# Runtime Nginx upstream replacement.
replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_BACKEND_UPSTREAM__" "${NGINX_BACKEND_UPSTREAM:-http://backend:5055}"
replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_TYPEDB_UPSTREAM__" "${NGINX_TYPEDB_UPSTREAM:-http://backend:9991}"

is_true() {
  [ "${1:-false}" = "true" ]
}

validate_bool_env() {
  flag="$1"
  value="$2"
  case "$value" in true|false) ;; *) echo "$flag must be true or false" >&2; exit 1 ;; esac
}

validate_bool_env NGINX_TLS_ENABLED "${NGINX_TLS_ENABLED:-false}"
validate_bool_env NGINX_HTTP_REDIRECT_TO_HTTPS "${NGINX_HTTP_REDIRECT_TO_HTTPS:-false}"
validate_bool_env NGINX_X_FRAME_OPTIONS_ENABLED "${NGINX_X_FRAME_OPTIONS_ENABLED:-false}"
validate_bool_env NGINX_X_XSS_PROTECTION_ENABLED "${NGINX_X_XSS_PROTECTION_ENABLED:-false}"
validate_bool_env NGINX_HSTS_ENABLED "${NGINX_HSTS_ENABLED:-false}"

if is_true "${NGINX_TLS_ENABLED:-false}"; then
  cert_file="${NGINX_TLS_CERT_FILE:-server.crt}"
  key_file="${NGINX_TLS_KEY_FILE:-server.key}"
  case "${cert_file}" in ''|*/*|*\\*|*[!A-Za-z0-9._-]*) echo "Invalid NGINX_TLS_CERT_FILE" >&2; exit 1 ;; esac
  case "${key_file}" in ''|*/*|*\\*|*[!A-Za-z0-9._-]*) echo "Invalid NGINX_TLS_KEY_FILE" >&2; exit 1 ;; esac
  [ -f "/etc/nginx/tls/${cert_file}" ] || { echo "TLS certificate not found: /etc/nginx/tls/${cert_file}" >&2; exit 1; }
  [ -f "/etc/nginx/tls/${key_file}" ] || { echo "TLS private key not found: /etc/nginx/tls/${key_file}" >&2; exit 1; }
  cp /etc/nginx/nginx-tls.conf.template /etc/nginx/conf.d/default.conf
  replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_BACKEND_UPSTREAM__" "${NGINX_BACKEND_UPSTREAM:-http://backend:5055}"
  replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_TYPEDB_UPSTREAM__" "${NGINX_TYPEDB_UPSTREAM:-http://backend:9991}"
  replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_TLS_CERT_FILE__" "${cert_file}"
  replace_placeholder_in_file "/etc/nginx/conf.d/default.conf" "__NGINX_TLS_KEY_FILE__" "${key_file}"
else
  cert_file=""
  key_file=""
fi

header_http="/etc/nginx/security-headers-http.conf"
header_https="/etc/nginx/security-headers-https.conf"
: >"${header_http}"
: >"${header_https}"

append_header() {
  file="$1"
  name="$2"
  value="$3"
  printf 'add_header %s "%s" always;\n' "${name}" "${value}" >>"${file}"
}

if is_true "${NGINX_X_FRAME_OPTIONS_ENABLED:-false}"; then
  case "${NGINX_X_FRAME_OPTIONS_VALUE:-DENY}" in
    DENY|SAMEORIGIN) frame_value="${NGINX_X_FRAME_OPTIONS_VALUE:-DENY}" ;;
    *) echo "Invalid NGINX_X_FRAME_OPTIONS_VALUE; use DENY or SAMEORIGIN" >&2; exit 1 ;;
  esac
  append_header "${header_http}" X-Frame-Options "${frame_value}"
  append_header "${header_https}" X-Frame-Options "${frame_value}"
fi

if is_true "${NGINX_X_XSS_PROTECTION_ENABLED:-false}"; then
  case "${NGINX_X_XSS_PROTECTION_VALUE:-1; mode=block}" in
    0) xss_value=0 ;;
    '1; mode=block') xss_value='1; mode=block' ;;
    *) echo "Invalid NGINX_X_XSS_PROTECTION_VALUE; use 0 or 1; mode=block" >&2; exit 1 ;;
  esac
  append_header "${header_http}" X-XSS-Protection "${xss_value}"
  append_header "${header_https}" X-XSS-Protection "${xss_value}"
fi

if is_true "${NGINX_HSTS_ENABLED:-false}"; then
  is_true "${NGINX_TLS_ENABLED:-false}" || { echo "NGINX_HSTS_ENABLED requires HTTPS" >&2; exit 1; }
  hsts_age="${NGINX_HSTS_MAX_AGE:-16070400}"
  case "${hsts_age}" in ''|*[!0-9]*|0) echo "NGINX_HSTS_MAX_AGE must be a positive integer" >&2; exit 1 ;; esac
  append_header "${header_https}" Strict-Transport-Security "max-age=${hsts_age}"
fi

: > /etc/nginx/http-redirect-server.conf
if is_true "${NGINX_HTTP_REDIRECT_TO_HTTPS:-false}"; then
  is_true "${NGINX_TLS_ENABLED:-false}" || { echo "NGINX_HTTP_REDIRECT_TO_HTTPS requires HTTPS" >&2; exit 1; }
  https_port="${NGINX_HTTPS_PORT:-443}"
  case "${https_port}" in ''|*[!0-9]*) echo "NGINX_HTTPS_PORT must be a valid port" >&2; exit 1 ;; esac
  [ "${https_port}" -ge 1 ] && [ "${https_port}" -le 65535 ] || { echo "NGINX_HTTPS_PORT must be a valid port" >&2; exit 1; }
  if [ "${https_port}" = 443 ]; then
    printf 'return 308 https://$host$request_uri;\n' > /etc/nginx/http-redirect-server.conf
  else
    printf 'return 308 https://$host:%s$request_uri;\n' "${https_port}" > /etc/nginx/http-redirect-server.conf
  fi
fi
