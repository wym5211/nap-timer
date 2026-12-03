#!/usr/bin/env bash
# 真机 / 模拟器侧「锁屏」与「重启」验收脚本。
#
# 设计文档第四节明确「模拟器测试不能代替真机验证」，所以真机上直接跑这一份即可：
#   ANDROID_SERIAL=<真机序列号> ./scripts/verify-device-scenarios.sh --all
#
# 默认只做安装 / 授权 / 设备侧 instrumentation 测试，**不会重启设备**。
# 真正跨设备重启必须显式 --reboot，并在执行 adb reboot 前停住等待输入 YES
# （CI 用 --yes 表示已明确授权）。确认前不会发出任何重启命令。
#
# 用法：
#   ./scripts/verify-device-scenarios.sh                 # 安装 + 授权 + 设备侧测试
#   ./scripts/verify-device-scenarios.sh --no-setup     # 只跑设备侧测试
#   ./scripts/verify-device-scenarios.sh --reboot       # 追加真重启两阶段（需交互确认）
#   ./scripts/verify-device-scenarios.sh --all --yes    # 全流程，非交互（CI）
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash 会把 /proc/uptime 之类误转成 Windows 路径

cd "$(dirname "$0")/.."
APK="app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
PKG="com.naptimer"
TEST_PKG="com.naptimer.test"
RUNNER="$TEST_PKG/androidx.test.runner.AndroidJUnitRunner"
BOOT_CLASS="com.naptimer.NapBootRecoveryDeviceTest"
DEVICE_CLASSES="com.naptimer.NapLockScreenDeviceTest,com.naptimer.NapBootRecoveryDeviceTest"
BOOT_TIMEOUT=240
# sys.boot_completed=1 只表示开机广播"开始"，不代表所有接收器已跑完：实测这台设备
# 有 112 个接收器、completeLatency 近 60s。必须轮询等恢复真正落地，不能固定 sleep。
RECOVER_TIMEOUT=180

ADB=(adb)
[[ -n "${ANDROID_SERIAL:-}" ]] && ADB+=(-s "$ANDROID_SERIAL")

DO_SETUP=1
DO_TESTS=1
DO_REBOOT=0
ASSUME_YES=0

usage() {
    sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
}
while [[ $# -gt 0 ]]; do
    case "$1" in
        --all)        DO_SETUP=1; DO_TESTS=1; DO_REBOOT=1 ;;
        --setup-only) DO_SETUP=1; DO_TESTS=0; DO_REBOOT=0 ;;
        --no-setup)   DO_SETUP=0 ;;
        --reboot)     DO_REBOOT=1 ;;
        --yes)        ASSUME_YES=1 ;;
        -h|--help)    usage ;;
        *) echo "未知参数: $1" >&2; usage ;;
    esac
    shift
done

log()  { printf '\n=== %s ===\n' "$1"; }
fail() { printf '\n[FAIL] %s\n' "$1" >&2; exit 1; }
adb_() { "${ADB[@]}" "$@"; }

require_device() {
    local state
    state=$(adb_ get-state 2>/dev/null || true)
    [[ "$state" == "device" ]] || fail "没有已就绪的设备（adb devices）；真机请确认已授权 USB 调试"
    printf '设备: %s / API %s\n' \
        "$(adb_ shell getprop ro.product.model | tr -d '\r')" \
        "$(adb_ shell getprop ro.build.version.sdk | tr -d '\r')"
}

# 95% 占用的 /data 会触发系统低存储保护，让 adb install 的 session 创建失败
# （Requested internal only, but not enough space）。只调整本测试设备的阈值。
lower_storage_threshold() {
    adb_ shell settings put global sys_storage_threshold_percentage 0 >/dev/null 2>&1 || true
    adb_ shell settings put global sys_storage_threshold_max_bytes 1048576 >/dev/null 2>&1 || true
    adb_ shell settings put global sys_storage_full_threshold_bytes 1048576 >/dev/null 2>&1 || true
}

install_one() {
    local apk="$1" out
    [[ -f "$apk" ]] || fail "找不到 $apk，请先跑 ./gradlew :app:assembleDebugAndroidTest"
    out=$(adb_ install -r -t -g "$apk" 2>&1) || true
    if ! printf '%s' "$out" | grep -q Success; then
        echo "首次安装失败，尝试调整低存储阈值后重试: $apk"
        lower_storage_threshold
        out=$(adb_ install -r -t -g "$apk" 2>&1) || true
        printf '%s' "$out" | grep -q Success \
            || fail "安装失败: $apk（检查设备剩余空间）: $(printf '%s' "$out" | tail -2)"
    fi
}

setup() {
    log "构建 debug 与 androidTest APK"
    ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest --console=plain --offline \
        | tail -4

    log "安装与授权"
    lower_storage_threshold
    install_one "$APK"
    install_one "$TEST_APK"
    for p in "$PKG" "$TEST_PKG"; do
        adb_ shell appops set "$p" SCHEDULE_EXACT_ALARM allow >/dev/null 2>&1 || true
        adb_ shell appops set "$p" USE_FULL_SCREEN_INTENT allow >/dev/null 2>&1 || true
    done
    for p in "$PKG" "$TEST_PKG"; do
        local granted
        granted=$(adb_ shell dumpsys package "$p" 2>/dev/null \
            | grep -c "POST_NOTIFICATIONS: granted=true" || true)
        printf '  %s: POST_NOTIFICATIONS granted=%s（精确闹钟 / 全屏 Intent 已 appops allow）\n' \
            "$p" "${granted:-0}"
    done
}

# 静态声明检查：setShowWhenLocked/setTurnScreenOn 在 API 27+ 走 Activity token，
# 运行时读不到 window flags，只能在 Manifest 层校验，锁屏可见性靠真机人工确认。
check_manifest() {
    log "Manifest 锁屏声明"
    local aapt=""
    for candidate in \
        "${ANDROID_HOME:-}/build-tools"/*/aapt* \
        "$HOME/AppData/Local/Android/Sdk/build-tools"/*/aapt*; do
        [[ -x "$candidate" ]] && { aapt="$candidate"; break; }
    done
    if [[ -z "$aapt" ]]; then
        echo "跳过：本机没有 aapt（不影响设备侧测试）"
        return 0
    fi
    local tree
    tree=$("$aapt" dump xmltree "$APK" AndroidManifest.xml 2>/dev/null || true)
    for attr in showWhenLocked turnScreenOn excludeFromRecents; do
        if echo "$tree" | grep -q "$attr"; then
            echo "  ok: AndroidManifest.xml 含 android:$attr"
        else
            fail "AndroidManifest.xml 缺少 android:$attr"
        fi
    done
}

run_device_tests() {
    log "设备侧 instrumentation 测试（锁屏 4 条 + 开机恢复 2 条，跨重启 2 条自动跳过）"
    adb_ shell am instrument -w -e class "$DEVICE_CLASSES" "$RUNNER" \
        | tee /tmp/nap-device-tests.log | grep -E "OK \(|Tests run|FAILURES|Error in" || true
    grep -q "OK (" /tmp/nap-device-tests.log || fail "设备侧测试未全绿，详见 /tmp/nap-device-tests.log"
}

wait_for_boot() {
    local deadline=$((SECONDS + BOOT_TIMEOUT))
    while (( SECONDS < deadline )); do
        local state
        state=$(adb_ get-state 2>/dev/null || true)
        if [[ "$state" == "device" ]] &&
           [[ "$(adb_ shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == "1" ]]; then
            return 0
        fi
        sleep 3
    done
    return 1
}

# 真重启两阶段：arm -> am start 解除 stopped state -> adb reboot -> 黑盒查闹钟 -> verify
reboot_flow() {
    log "真重启两阶段（arm / reboot / verify）"
    if (( ! ASSUME_YES )); then
        printf '⚠️  即将执行 adb reboot，会中断当前设备（%s）并持续约 1-2 分钟。\n' \
            "$(adb_ shell getprop ro.product.model | tr -d '\r')"
        printf '确认要重启请输入 YES（其它任意输入取消，重启阶段不会执行）: '
        read -r answer
        [[ "$answer" == "YES" ]] || fail "已取消：没有执行任何重启命令"
    else
        echo "--yes 已显式授权，继续执行 adb reboot"
    fi

    log "阶段一 arm：重启前建立 ACTIVE 会话并记录期望值"
    adb_ shell am instrument -w -e stage arm -e class "$BOOT_CLASS#armBeforeReboot" "$RUNNER" \
        | tee /tmp/nap-reboot-arm.log \
        | grep -E "OK \(|INSTRUMENTATION_STATUS: (sessionId|endWall|minutes)|FAILURES|Error in" || true
    grep -q "OK (1 test)" /tmp/nap-reboot-arm.log \
        || fail "arm 阶段失败，详见 /tmp/nap-reboot-arm.log"
    # am instrument 会 force-stop target package，必须显式启动一次，
    # 否则重启后 app 仍处于 stopped state，收不到 BOOT_COMPLETED。
    adb_ shell am start -n "$PKG/.MainActivity" >/dev/null
    sleep 2

    local pre_uptime pre_boot pre_alarms
    pre_uptime=$(adb_ shell cat /proc/uptime | awk '{print $1}' | tr -d '\r')
    pre_boot=$(adb_ shell settings get global boot_count | tr -d '\r')
    pre_alarms=$(adb_ shell dumpsys alarm | grep -c "com.naptimer" || true)
    printf '重启前: uptime=%s boot_count=%s alarm_lines=%s\n' "$pre_uptime" "$pre_boot" "$pre_alarms"
    [[ "${pre_alarms:-0}" -gt 0 ]] || fail "arm 阶段没有排上真系统闹钟"

    log "执行 adb reboot"
    adb_ reboot
    adb_ wait-for-device >/dev/null 2>&1 || true
    wait_for_boot || fail "设备 ${BOOT_TIMEOUT}s 内未完成启动"
    local post_uptime post_boot
    post_uptime=$(adb_ shell cat /proc/uptime | awk '{print $1}' | tr -d '\r')
    post_boot=$(adb_ shell settings get global boot_count | tr -d '\r')

    echo "已启动，轮询等待 BOOT_COMPLETED 恢复落地（最多 ${RECOVER_TIMEOUT}s）"
    local recover_deadline=$((SECONDS + RECOVER_TIMEOUT)) post_alarms=0
    while (( SECONDS < recover_deadline )); do
        post_alarms=$(adb_ shell dumpsys alarm | grep -c "com.naptimer" || true)
        (( post_alarms > 0 )) && break
        sleep 5
    done
    printf '重启后: uptime=%s boot_count=%s alarm_lines=%s\n' "$post_uptime" "$post_boot" "$post_alarms"

    awk -v a="$post_uptime" -v b="$pre_uptime" 'BEGIN { exit !(a+0 < b+0) }' \
        || fail "uptime 没有回退，设备可能并未真正重启（$pre_uptime -> $post_uptime）"
    # 部分 ROM/模拟器重启后不更新 BOOT_COUNT（设计文档已把它列为不可用边界），
    # 所以这里只提示；"真的重启了"以 uptime 回退为准，不以它为准。
    if [[ "$post_boot" != "null" && "$pre_boot" != "null" && "$post_boot" == "$pre_boot" ]]; then
        echo "注意：BOOT_COUNT 未变化（$pre_boot），该设备不维护此值；以 uptime 回退为重启证据"
    fi
    [[ "${post_alarms:-0}" -gt 0 ]] || fail \
        "开机广播 ${RECOVER_TIMEOUT}s 内没有恢复闹钟。排查：app 是否被 force-stop（dumpsys package $PKG | grep stopped）、
        厂商 ROM 是否禁止自启动、NapBootReceiver 是否收到 BOOT_COMPLETED（adb logcat -d | grep $PKG）。
        注意等待期间不要跑 am instrument——它会 force-stop app，直接掐掉待处理的开机广播。"

    log "阶段二 verify：会话、时基、闹钟逐项断言"
    adb_ shell am instrument -w -e stage verify -e class "$BOOT_CLASS#verifyAfterReboot" "$RUNNER" \
        | tee /tmp/nap-reboot-verify.log | grep -E "OK \(|INSTRUMENTATION_STATUS: verify|FAILURES|Error in" || true
    grep -q "OK (1 test)" /tmp/nap-reboot-verify.log \
        || fail "重启后校验失败，详见 /tmp/nap-reboot-verify.log"
}

log "设备侧验收开始"
require_device
(( DO_SETUP ))  && setup
check_manifest
(( DO_TESTS ))  && run_device_tests
(( DO_REBOOT )) && reboot_flow
log "完成"
if (( ! DO_REBOOT )); then
    echo "提示：真重启阶段未执行（默认跳过）。要覆盖跨重启恢复请跑："
    echo "      ANDROID_SERIAL=<设备> ./scripts/verify-device-scenarios.sh --all"
fi
