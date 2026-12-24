#!/usr/bin/env bash
# 只访问调试包自己的日志，不需要 Web 服务。
set -euo pipefail
device="${LEGADO_OHOS_DEVICE:-192.168.10.26:40233}"
sdk="${DEVECO_SDK_HOME:-/Applications/DevEco-Studio.app/Contents/sdk}"
hdc="${HDC:-$sdk/default/openharmony/toolchains/hdc}"
if [[ ! -x "$hdc" ]]; then hdc=hdc; fi
action="${1:-logs}"
limit="${2:-120}"
if [[ ! "$limit" =~ ^[1-9][0-9]{0,3}$ ]]; then
    echo '行数范围为 1–9999' >&2
    exit 2
fi
case "$action" in
    logs) filter='' ;;
    startup) filter=" | grep -E '\[(APP|STARTUP)\]'" ;;
    perf) filter=" | grep -E '\[(PERF|STARTUP|STALL)\]'" ;;
    read) filter=" | grep -E '\[(ACTION|READ|PERF|ERROR|STALL)\]'" ;;
    net) filter=" | grep -F '[NET]'" ;;
    crash|clear-logs|clear-crash) ;;
    *) echo '用法: bash scripts/ohos-logs.sh {logs|startup|perf|read|net|crash|clear-logs|clear-crash} [行数]' >&2; exit 2 ;;
esac

"$hdc" tconn "$device" >&2
files=/data/app/el2/100/base/shutiao.reader.debug/haps/entry/files
if [[ "$action" == crash || "$action" == clear-crash ]]; then
    pattern='log/crash-*.log'
else
    pattern='diagnostics/events.1.log diagnostics/events.log'
fi
case "$action" in
    clear-logs|clear-crash)
        command="for f in $pattern; do
            if [ -f \"\$f\" ]; then rm -f \"\$f\" || exit 1; fi
        done; echo CLEARED" ;;
    crash)
        command="for f in $pattern; do
            if [ -f \"\$f\" ]; then echo \"--- \$f ---\"; head -n $limit \"\$f\"; fi
        done; echo DONE" ;;
    *)
        command="(for f in $pattern; do
            if [ -f \"\$f\" ]; then cat \"\$f\"; fi
        done)$filter | tail -n $limit; echo DONE" ;;
esac
# HDC 某些版本在远端失败时也返回 0，校验末行以免误报成功。
output=$("$hdc" -t "$device" shell "cd $files && ( $command )" | tr -d '\r')
case "$output" in
    CLEARED) echo "已清除 $action 对应的日志" ;;
    DONE) echo '没有匹配的日志' ;;
    *$'\nDONE') printf '%s\n' "${output%$'\nDONE'}" ;;
    *) echo "读取或清除失败：$output" >&2; exit 1 ;;
esac
