#!/usr/bin/env bash
# 把 Azure 金鑰和（可選的）Claude 校稿金鑰，經 Wi-Fi 傳給眼鏡上的即時字幕（眼鏡模式，ADR-050）。
# 眼鏡畫面會顯示位址（192.168.x.x:8765）和 4 位數代碼。電腦要和眼鏡連同一個 Wi-Fi，只在家用網路使用。
# 金鑰只在記憶體裡，從標準輸入送給 curl，不會寫進檔案、指令列或 shell 紀錄。留空的項目不會送出。
set -euo pipefail

read -r -p "眼鏡位址（例如 192.168.1.23，不用打 :8765）: " addr
addr="${addr%%:*}"
read -r -p "4 位數代碼: " code
read -r -p "Azure 區域 [eastasia]: " region
region="${region:-eastasia}"
read -r -s -p "Azure 金鑰（不顯示，可留空）: " azure; echo
read -r -s -p "Claude（Anthropic）金鑰，用於 AI 校稿（不顯示，可留空）: " anthropic; echo

if [[ -z "$azure" && -z "$anthropic" ]]; then
  echo "兩個金鑰都是空的，沒有送出。" >&2
  exit 1
fi

body=""
if [[ -n "$azure" ]]; then body+="AZURE_SPEECH_KEY=${azure}"$'\n'"AZURE_SPEECH_REGION=${region}"$'\n'; fi
if [[ -n "$anthropic" ]]; then body+="ANTHROPIC_API_KEY=${anthropic}"$'\n'; fi

if reply=$(printf '%s' "$body" | curl -sS --max-time 10 -X POST "http://${addr}:8765/key?code=${code}" --data-binary @-); then
  echo "眼鏡回覆：${reply}"
  [[ "$reply" == "saved" ]] && echo "已送出。" || exit 1
else
  echo "連不到眼鏡：請確認位址、代碼，以及電腦和眼鏡在同一個 Wi-Fi。" >&2
  exit 1
fi
