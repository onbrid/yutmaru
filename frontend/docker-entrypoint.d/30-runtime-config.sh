#!/bin/sh
set -eu

base_url="${YUTMARU_PUBLIC_BASE_URL:-}"
case "$base_url" in
  "") ;;
  http://*|https://*)
    case "$base_url" in
      *[!A-Za-z0-9:./-]*)
        echo "YUTMARU_PUBLIC_BASE_URL contains unsupported characters" >&2
        exit 1
        ;;
    esac
    ;;
  *)
    echo "YUTMARU_PUBLIC_BASE_URL must start with http:// or https://" >&2
    exit 1
    ;;
esac

printf 'window.YUTMARU_PUBLIC_BASE_URL = "%s";\n' "$base_url" > /usr/share/nginx/html/runtime-config.js
