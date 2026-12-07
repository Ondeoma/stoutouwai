#!/usr/bin/env bash
# 複数台の構成（scripts/ha-up.sh）の試験: ノードを止めながら、金庫の秘密の値を書き込み、別のノードで読み出して値が一致するか
# （全ノードが同じ親鍵 MASTER_KEY で復号できるか）を確かめる（流れは lib.sh の ha_check）
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/lib.sh
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
VAULT="ha-$(date +%s)"
ha_prepare() { ha_api POST /api/vaults "{\"name\":\"$VAULT\",\"description\":\"HA 試験\"}" >/dev/null; }
# 題名（日本語）はパスに使えないので、パスは ha/<連番> にし、書き込んだ値を $WORK に控える. ID としてパスを出す
ha_create() {
  local n p v
  n=$(ls "$WORK" | wc -l | tr -d ' '); p="ha/s$n"; v="$1 $(openssl rand -hex 16)"
  ha_api PUT "/api/vaults/$VAULT/secrets/$p" "{\"value\":\"$v\"}" >/dev/null
  printf '%s' "$v" > "$WORK/s$n"
  echo "$p"
}
# ラウンドロビンで書き込んだのとは別のノードに当たる. 復号した値が控えと一致すれば成功
ha_read() { [ "$(ha_api GET "/api/vaults/$VAULT/secrets/$1" | ha_json "d['value']")" = "$(cat "$WORK/${1#ha/}")" ]; }
ha_count() { ha_api GET "/api/vaults/$VAULT/secrets" | ha_json "len(d)"; }
ha_check
