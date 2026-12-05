#!/usr/bin/env bash
# stoutouwai の金庫から、シークレットをまとめて取り出す（標準出力に書く）.
#
#   STOUTOUWAI_URL=https://stoutouwai.example.com STOUTOUWAI_TOKEN=stoutouwai_vt_... \
#     scripts/fetch-env.sh <金庫> [接頭辞（例: prod/）] > .env
#
# 形式は FORMAT で選ぶ（dotenv〈既定〉・systemd〈EnvironmentFile 用〉・shell〈export 付き〉・json）。
# 時間の上限は STOUTOUWAI_CONNECT_TIMEOUT（接続、既定 5 秒）と STOUTOUWAI_TIMEOUT（全体、既定 20 秒）。
# 接頭辞の下のパスは、接頭辞を除き / を _ にした名前になる（prod/db/PASSWORD → db_PASSWORD）。
# 例: eval "$(FORMAT=shell scripts/fetch-env.sh infra prod/)"
set -euo pipefail

if [ $# -lt 1 ] || [ -z "${STOUTOUWAI_URL:-}" ] || [ -z "${STOUTOUWAI_TOKEN:-}" ]; then
  sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//' >&2
  exit 2
fi

vault="$1"
prefix="${2:-}"
format="${FORMAT:-dotenv}"

# URL の値として安全な形にする（英数字と - _ . ~ のほかは %XX）
urlenc() {
  local s="$1" out="" c i
  for ((i = 0; i < ${#s}; i++)); do
    c="${s:i:1}"
    case "$c" in
      [a-zA-Z0-9.~_-]) out+="$c" ;;
      *) out+=$(printf '%%%02X' "'$c") ;;
    esac
  done
  printf '%s' "$out"
}

# トークンを平文で流さないよう、http はこの機械の中（localhost・127.0.0.1）だけに許す
case "$STOUTOUWAI_URL" in
  https://*) proto='=https' ;;
  http://localhost[:/]* | http://localhost | http://127.0.0.1[:/]* | http://127.0.0.1) proto='=http' ;;
  *) echo "STOUTOUWAI_URL は https:// で指定してください（http は localhost だけ）" >&2; exit 2 ;;
esac

url="${STOUTOUWAI_URL%/}/api/vaults/$(urlenc "$vault")/env?format=$(urlenc "$format")"
[ -n "$prefix" ] && url+="&prefix=$(urlenc "$prefix")"

# トークンはコマンドラインに出さない（ps で見えないよう、ヘッダーは標準入力から渡す）
printf 'Authorization: Bearer %s\n' "$STOUTOUWAI_TOKEN" |
  curl -fsS --proto "$proto" --connect-timeout "${STOUTOUWAI_CONNECT_TIMEOUT:-5}" --max-time "${STOUTOUWAI_TIMEOUT:-20}" -H @- "$url"
