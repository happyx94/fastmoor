#!/usr/bin/env bash
# Fastmoor emulator end-to-end harness (CI lane). Contract: docs/AUTOMATION.md (broadcasts + `Fastmoor: EVT` logcat lines).
#
#   bash ci/run_e2e.sh <api> <outdir>
#
# Runs inside reactivecircus/android-emulator-runner on GitHub Actions (needs KVM). Measures host-side
# `date +%s%3N` deltas, polling every 250 ms with explicit timeouts. Writes:
#   <outdir>/results.tsv   check<TAB>PASS|FAIL|SKIP<TAB>measured values<TAB>notes
#   <outdir>/summary.json  counts + device facts + crash counts
#   <outdir>/events.txt    every `Fastmoor: EVT` line (all logcat captures, de-duplicated)
#   <outdir>/logcat/       streamed segments (restarted after reboot / adbd restart) + -d / -b crash snapshots
#   <outdir>/ui/           every uiautomator dump      <outdir>/shots/   screenshots
#   <outdir>/dumps/        device facts, dumpsys excerpts, broadcast replies, STATUS lines
# Exit code 1 if any check FAILs (the job turns red), 0 otherwise.
set -uo pipefail

API="${1:?usage: run_e2e.sh <api> <outdir>}"
OUT="${2:?usage: run_e2e.sh <api> <outdir>}"
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
APK="${APK:-$HERE/app.apk}"
PKG=com.lulabs.fastmoor
RCV="$PKG/.AutomationReceiver"
WSS=android.permission.WRITE_SECURE_SETTINGS
mkdir -p "$OUT/ui" "$OUT/shots" "$OUT/logcat" "$OUT/dumps"
OUT="$(cd "$OUT" && pwd)"
RES="$OUT/results.tsv"
: > "$RES"
exec > >(tee -a "$OUT/console.log") 2>&1

# Deltas use the host's monotonic clock (/proc/uptime, 10 ms resolution, no fork): run 41180283645 showed negative
# `date +%s%3N` deltas (runner wall clock stepping). Wall time is recorded once in dumps/device.txt.
now() { local up; read -r up _ < /proc/uptime; up=${up/./}; printf '%s' "$(( 10#$up * 10 ))"; }
T_START=$(now)
log() { echo "[e2e api$API +$(( $(now) - T_START ))ms] $*"; }

# ---------------------------------------------------------------- results
clean() { local s="$1"; s="${s//$'\t'/ }"; s="${s//$'\r'/}"; s="${s//$'\n'/ ; }"; printf '%s' "${s:0:1800}"; }
result() { # check status measured notes
  printf '%s\t%s\t%s\t%s\n' "$1" "$2" "$(clean "${3:-}")" "$(clean "${4:-}")" >> "$RES"
  log "RESULT $1 $2 | ${3:-} | ${4:-}"
}

# ---------------------------------------------------------------- adb helpers (every call bounded)
sh_() { timeout "${SH_T:-60}" adb shell "$@" 2>&1 | tr -d '\r'; }
sget() { local v; v=$(timeout 20 adb shell settings get "$1" "$2" 2>/dev/null | tr -d '\r\n'); [ "$v" = null ] && v=""; printf '%s' "$v"; }
sput() { timeout 20 adb shell settings put "$1" "$2" "$3" >/dev/null 2>&1; }
shot() { timeout 30 adb exec-out screencap -p > "$OUT/shots/$1.png" 2>/dev/null; log "screenshot $1.png ($(stat -c %s "$OUT/shots/$1.png" 2>/dev/null || echo 0) bytes)"; }
key() { timeout 10 adb shell input keyevent "$1" >/dev/null 2>&1; }
tap() { log "tap $1,$2"; timeout 15 adb shell input tap "$1" "$2" >/dev/null 2>&1; }
swipe_up() { timeout 15 adb shell input swipe $((SW / 2)) $((SH * 3 / 4)) $((SW / 2)) $((SH / 4)) 400 >/dev/null 2>&1; }
perm_state() { # true|false|absent
  local l; l=$(sh_ dumpsys package "$PKG" | grep -o "WRITE_SECURE_SETTINGS: granted=[a-z]*" | head -1)
  if [ -n "$l" ]; then printf '%s' "${l##*=}"; else printf 'absent'; fi
}
ipv4() { sh_ ip -4 addr show wlan0 | awk '/inet /{print $2; exit}'; }
listen5555() { # LISTEN sockets on :5555 inside the guest (/proc/net + netstat)
  local p n
  p=$(sh_ cat /proc/net/tcp /proc/net/tcp6 2>/dev/null | awk '$2 ~ /:15B3$/ && $4 == "0A"' | wc -l)
  n=$(sh_ netstat -ltn 2>/dev/null | grep -c ':5555 ')
  printf 'proc=%s,netstat=%s' "$p" "$n"
}
awake() {
  sh_ svc power stayon true >/dev/null
  sput global stay_on_while_plugged_in 7
  sput system screen_off_timeout 1800000
  key KEYCODE_WAKEUP; sh_ wm dismiss-keyguard >/dev/null; key 82
}
wait_boot() { # <timeout_ms> → BOOT_MS
  local to=$1 t0; t0=$(now)
  timeout $((to / 1000)) adb wait-for-device
  while :; do
    if [ "$(sh_ getprop sys.boot_completed | tr -d '\n')" = 1 ]; then BOOT_MS=$(( $(now) - t0 )); return 0; fi
    if (( $(now) - t0 >= to )); then BOOT_MS=$(( $(now) - t0 )); return 1; fi
    sleep 0.25
  done
}

# Broadcasts. `am broadcast` is serialized and waits until the receiver's goAsync() work finishes, so long
# operations go to the background (bcb) and the harness measures via logcat instead.
bc() {
  local name=$1; shift
  log "broadcast $name $*"
  { echo "[+$(( $(now) - T_START ))ms] $name $*"; timeout "${BC_T:-90}" adb shell am broadcast -f 32 -n "$RCV" -a "$PKG.action.$name" "$@" 2>&1 | tr -d '\r'; } >> "$OUT/dumps/broadcasts.txt"
}
BG_PIDS=()
bcb() { bc "$@" & BG_PIDS+=("$!"); }

# ---------------------------------------------------------------- logcat stream (segments)
SEG=0; LC_PID=""
seg_file() { printf '%s/logcat/stream-%02d.txt' "$OUT" "$1"; }
lc_stop() { if [ -n "$LC_PID" ]; then kill "$LC_PID" 2>/dev/null; wait "$LC_PID" 2>/dev/null; LC_PID=""; fi; }
lc_start() {
  lc_stop; SEG=$((SEG + 1))
  adb logcat -v threadtime > "$(seg_file $SEG)" 2>&1 &
  LC_PID=$!; log "logcat stream segment $SEG (pid $LC_PID)"
}
lc_alive() { [ -n "$LC_PID" ] && kill -0 "$LC_PID" 2>/dev/null; }
lc_ensure() { lc_alive || { [ "$(adb get-state 2>/dev/null)" = device ] && lc_start; }; return 0; }
lc_snapshot() { # <tag>
  timeout 60 adb logcat -d -v threadtime > "$OUT/logcat/dump-$1.txt" 2>/dev/null
  timeout 30 adb logcat -b crash -d -v threadtime > "$OUT/logcat/crash-$1.txt" 2>/dev/null
  log "logcat snapshot $1 ($(wc -l < "$OUT/logcat/dump-$1.txt") lines, crash buffer $(wc -l < "$OUT/logcat/crash-$1.txt"))"
}
mark() { local f; f=$(seg_file $SEG); printf '%s:%s' "$SEG" "$( [ -f "$f" ] && wc -l < "$f" || echo 0)"; }
since() { # lines after a mark, across later segments
  local s=${1%%:*} l=${1##*:} i f
  for ((i = s; i <= SEG; i++)); do
    f=$(seg_file $i); [ -f "$f" ] || continue
    if [ "$i" -eq "$s" ]; then tail -n +$((l + 1)) "$f"; else cat "$f"; fi
  done
}
evt_since() { since "$1" | grep -E '[[:space:]]Fastmoor[[:space:]]*: EVT '; }
brief() { sed -E 's/^[0-9-]+ ([0-9:.]+) .*: (EVT .*)$/\1 \2/'; }
evt_brief() { # <mark> [ERE filter] → "hh:mm:ss.mmm EVT … | …"
  if [ -n "${2:-}" ]; then evt_since "$1" | grep -E "$2" | brief | paste -sd'|' | sed 's/|/ | /g'
  else evt_since "$1" | brief | paste -sd'|' | sed 's/|/ | /g'; fi
}
settle() { sleep "${1:-1}"; }
# wait_evt <mark> <NAME|NAME2> <timeout_ms> [t0] [extra ERE] → WAIT_LINE, WAIT_MS; 0 when found
wait_evt() {
  local mk=$1 names=$2 to=$3 t0=${4:-} extra=${5:-.} l
  [ -z "$t0" ] && t0=$(now)
  while :; do
    l=$(evt_since "$mk" | grep -E ": EVT ($names)( |\$)" | grep -E -m1 -- "$extra")
    if [ -n "$l" ]; then WAIT_LINE=$(printf '%s' "$l" | brief); WAIT_MS=$(( $(now) - t0 )); return 0; fi
    if (( $(now) - t0 >= to )); then WAIT_LINE=""; WAIT_MS=$(( $(now) - t0 )); return 1; fi
    lc_ensure; sleep 0.25
  done
}
# wait_setting <ns> <key> <want> <timeout_ms> [t0] → WAIT_VAL, WAIT_MS; 0 when reached
wait_setting() {
  local ns=$1 k=$2 want=$3 to=$4 t0=${5:-}
  [ -z "$t0" ] && t0=$(now)
  while :; do
    WAIT_VAL=$(sget "$ns" "$k")
    if [ "$WAIT_VAL" = "$want" ]; then WAIT_MS=$(( $(now) - t0 )); return 0; fi
    if (( $(now) - t0 >= to )); then WAIT_MS=$(( $(now) - t0 )); return 1; fi
    sleep 0.25
  done
}
field() { printf '%s' "$1" | grep -oE "(^| )$2=[^ ]*" | head -1 | sed -E "s/^ ?$2=//"; }

# ---------------------------------------------------------------- uiautomator
UI_N=0; UI_XML=""
ui_dump() { # <name> → UI_XML; 1 if no hierarchy could be dumped
  local i
  UI_N=$((UI_N + 1)); UI_XML="$OUT/ui/$(printf %03d $UI_N)-$1.xml"
  for i in 1 2 3; do
    timeout 10 adb shell rm -f /data/local/tmp/ui.xml >/dev/null 2>&1
    timeout 40 adb shell uiautomator dump /data/local/tmp/ui.xml >/dev/null 2>&1
    timeout 20 adb exec-out cat /data/local/tmp/ui.xml > "$UI_XML" 2>/dev/null
    grep -q '<hierarchy' "$UI_XML" && return 0
    sleep 1
  done
  log "uiautomator dump failed ($1)"; return 1
}
ui_find() { python3 "$HERE/ui.py" find "$UI_XML" "$@" 2>>"$OUT/dumps/ui-matches.txt"; }
ui_has() { python3 "$HERE/ui.py" find "$UI_XML" "$@" >/dev/null 2>&1; }
# ui_wait <name> <timeout_ms> <find args…> → 0 when found (UI_XML holds the dump)
ui_wait() {
  local name=$1 to=$2 t0; shift 2; t0=$(now)
  while :; do
    ui_dump "$name" && ui_has "$@" && return 0
    (( $(now) - t0 >= to )) && return 1
    sleep 0.5
  done
}

# ---------------------------------------------------------------- shared state
HAS_WIFI=0; PAIRED=0; INSTALLED=0; SDK=""; SW=720; SH=1280; FINISHED=0; STATUS_LINE=""

ensure_adbwifi_on() { # harness-side restore (the network is trusted after (a)); prints a note
  local v; v=$(sget global adb_wifi_enabled)
  if [ "$v" = 1 ]; then printf 'already_1'; return 0; fi
  sput global adb_wifi_enabled 1
  if wait_setting global adb_wifi_enabled 1 8000 && sleep 2 && [ "$(sget global adb_wifi_enabled)" = 1 ]; then
    printf 'harness_restored_from_%s' "${v:-unset}"; return 0
  fi
  printf 'harness_restore_failed(value=%s)' "$(sget global adb_wifi_enabled)"; return 1
}

adbdm_brief() { # <mark> → framework lines that explain adb_wifi flips (AdbDebuggingManager, supplicant connect/disconnect)
  since "$1" | grep -E 'AdbDebuggingManager: (Not connected|Network disconnected|Network|Wifi|Wi-Fi|Disabling|Enabling|Allow|Trust)|wpa_supplicant: wlan0: CTRL-EVENT-(CONNECTED|DISCONNECTED)' \
    | sed -E 's/^[0-9-]+ ([0-9:.]+) +[0-9]+ +[0-9]+ [A-Z] /\1 /; s/ - Connection to ([0-9a-f:]+) completed.*/ \1/; s/ bssid=([0-9a-f:]+).*/ \1/' | sort -u -k1,1 | head -8 | paste -sd'|' | cut -c1-700
}

status_line() { # <tag> → STATUS_LINE
  local mk; settle 0.5; mk=$(mark); bc STATUS
  if wait_evt "$mk" STATUS 25000; then STATUS_LINE=$WAIT_LINE; else STATUS_LINE="(no STATUS within 25 s)"; fi
  echo "$1: $STATUS_LINE" >> "$OUT/dumps/status.txt"; log "STATUS[$1] $STATUS_LINE"
}

# shellcheck source=ci/e2e_engine.sh
source "$HERE/e2e_engine.sh"
source "$HERE/e2e_p2.sh"
source "$HERE/e2e_layout.sh"

# ================================================================= 0. setup
setup() {
  log "== 0. setup"
  adb start-server >/dev/null 2>&1
  ANDROID_SERIAL=$(adb devices | awk 'NR > 1 && $2 == "device" {print $1; exit}'); export ANDROID_SERIAL
  log "serial=$ANDROID_SERIAL"
  if ! wait_boot 600000; then result setup_boot FAIL "boot_completed not seen in ${BOOT_MS} ms" "emulator never finished booting"; return 1; fi
  timeout 20 adb logcat -G 16M >/dev/null 2>&1
  lc_start
  awake
  sput global window_animation_scale 0; sput global transition_animation_scale 0; sput global animator_duration_scale 0
  sput global development_settings_enabled 1
  SDK=$(sh_ getprop ro.build.version.sdk | tr -d '\n')
  local size; size=$(sh_ wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
  if [ -n "$size" ]; then SW=${size%x*}; SH=${size#*x}; fi
  {
    echo "api_matrix=$API"
    echo "host_wall_start_utc=$(date -u +%FT%T.%3NZ)"
    for p in ro.build.version.sdk ro.build.version.release ro.build.fingerprint ro.product.model ro.build.type \
             ro.adb.secure ro.kernel.qemu ro.boot.qemu service.adb.tcp.port persist.adb.tcp.port; do
      echo "$p=$(sh_ getprop $p | tr -d '\n')"
    done
    echo "wm_size=$size"
    echo "apk_sha256=$(sha256sum "$APK" | cut -d' ' -f1)"
    echo "listen5555_at_setup=$(listen5555)"
  } > "$OUT/dumps/device.txt"
  cat "$OUT/dumps/device.txt"
  result setup_boot PASS "sdk=$SDK release=$(sh_ getprop ro.build.version.release | tr -d '\n') screen=$size" "serial=$ANDROID_SERIAL"

  # Wi-Fi: on, wlan0 with an IPv4
  sh_ svc wifi enable >/dev/null
  local ip="" t0; t0=$(now)
  # `ip link` / bare `ip addr` print nothing for shell on these images; `ip -4 addr show wlan0` works -> poll it.
  while :; do ip=$(ipv4); [ -n "$ip" ] && break; (( $(now) - t0 >= 60000 )) && break; sleep 0.25; done
  local ipms=$(( $(now) - t0 ))
  { echo "### ip -4 addr show wlan0"; sh_ ip -4 addr show wlan0; echo "### cmd wifi status"; sh_ cmd wifi status | head -40
    echo "### dumpsys wifi (head)"; sh_ dumpsys wifi | head -60; echo "### ip addr"; sh_ ip addr; } > "$OUT/dumps/wifi-setup.txt"
  local ssid; ssid=$(sh_ cmd wifi status | grep -m1 -oE 'connected to "[^"]*"')
  if [ -n "$ip" ]; then
    HAS_WIFI=1
    result setup_wifi PASS "wlan0=$ip ip_wait_ms=$ipms ${ssid}" "listen5555_at_setup=$(listen5555)"
  else
    result setup_wifi SKIP "no wlan0 IPv4 after $ipms ms" "no Wi-Fi on this image: Wi-Fi-dependent checks are SKIPped"
  fi

  # install + launch
  local out perm0
  t0=$(now); out=$(timeout 240 adb install -r -g "$APK" 2>&1 | tr -d '\r' | tail -3 | paste -sd' ')
  if sh_ pm path "$PKG" | grep -q package:; then
    INSTALLED=1
    local ver; ver=$(sh_ dumpsys package "$PKG" | grep -m1 -oE 'versionName=[^ ]*')
    perm0=$(perm_state)
    # install -g also grants WRITE_SECURE_SETTINGS on these images. Revoke it BEFORE the first launch, as on a real phone:
    # otherwise the app's start-up keeper job writes adb_wifi_enabled=1 at once and Android's "Allow wireless debugging"
    # prompt covers MainActivity (seen in run 41184355557: launch FAIL, top=systemui WifiDebuggingActivity).
    if [ "$perm0" = true ]; then sh_ pm revoke "$PKG" "$WSS" >/dev/null; fi
    result install PASS "ms=$(( $(now) - t0 )) $ver wss_after_install_-g=$perm0 → revoked before first launch: $(perm_state)" "$out"
  else
    result install FAIL "ms=$(( $(now) - t0 ))" "$out"; return 1
  fi
  k_manifest_guards
  local mk; mk=$(mark)
  out=$(sh_ am start -W -n "$PKG/.MainActivity" | grep -E 'Status|TotalTime|Error' | paste -sd' ')
  sleep 2; shot 01-launch
  local top; top=$(sh_ dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity|ResumedActivity:' | head -2 | paste -sd' ')
  if printf '%s' "$top" | grep -q "$PKG"; then
    result launch PASS "$out" "resumed=$(printf '%s' "$top" | grep -oE "$PKG/[^ }]*" | head -1) evts: $(evt_brief "$mk")"
  else result launch FAIL "$out" "top: $top"; fi

  # UI smoke on first launch (tabs, controls, screenshots) + built-in keeper macro present and ON
  ui_smoke_initial
  status_line after-launch
  return 0
}

# ================================================================= (a) grant + keeper → adb_wifi_enabled=1
sec_a() {
  log "== (a) grant + keeper"
  local mk t0 p note="" c
  # a0 negative control: ENSURE without WRITE_SECURE_SETTINGS → NO_PERMISSION
  p=$(perm_state)
  if [ "$p" = true ]; then sh_ pm revoke "$PKG" "$WSS" >/dev/null; note="install -g had granted it; revoked first (now $(perm_state))"; fi
  sput global adb_wifi_enabled 0; settle
  mk=$(mark); t0=$(now); bc ENSURE
  if wait_evt "$mk" 'NO_PERMISSION|ALREADY_ON|NO_WIFI|ENABLE_WRITE|ENABLE_OK|NOT_STUCK|BACKOFF|LOOP_GUARD' 15000 "$t0"; then
    if [[ $WAIT_LINE == *"EVT NO_PERMISSION"* ]]; then result a0_no_permission PASS "ms=$WAIT_MS $WAIT_LINE" "perm before=$p $note"
    else result a0_no_permission FAIL "ms=$WAIT_MS $WAIT_LINE" "expected NO_PERMISSION before the grant; perm before=$p $note"; fi
  else result a0_no_permission FAIL "no keeper EVT within ${WAIT_MS} ms" "perm before=$p $note"; fi

  sh_ pm grant "$PKG" "$WSS" >/dev/null
  local pg; pg=$(perm_state)
  if [ "$HAS_WIFI" != 1 ]; then
    for c in a1_not_stuck_notified a2_approval_notification a3_system_prompt_ui a4_enabled_after_allow a5_final_value; do
      result "$c" SKIP "" "no Wi-Fi on this image"; done
    return 0
  fi

  # a1: value 0, KEEPER_ON, ENSURE → on a never-trusted network Android flips it back to 0 and prompts
  sput global adb_wifi_enabled 0; settle
  mk=$(mark)
  bc KEEPER_ON
  local kline=""; wait_evt "$mk" KEEPER_ON 10000 && kline=$WAIT_LINE
  t0=$(now); bc ENSURE
  local outcome="" oms notified="" v_after write
  wait_evt "$mk" 'NOT_STUCK|ENABLE_OK|ALREADY_ON|NO_PERMISSION|NO_WIFI|BACKOFF|LOOP_GUARD|VERIFY_INTERRUPTED|WIFI_NOT_READY' 45000 "$t0" && outcome=$WAIT_LINE
  oms=$WAIT_MS
  if [[ $outcome == *"EVT NOT_STUCK"* ]]; then wait_evt "$mk" NEEDS_APPROVAL_NOTIFIED 6000 && notified=$WAIT_LINE; fi
  v_after=$(sget global adb_wifi_enabled)
  write=$(evt_since "$mk" | grep -m1 ': EVT ENABLE_WRITE' | brief)
  if [[ $outcome == *"EVT NOT_STUCK"* && -n $notified ]]; then
    result a1_not_stuck_notified PASS "ensure→outcome ms=$oms | $write | $outcome | $notified | adb_wifi_enabled=$v_after" "perm=$pg keeper_on: ${kline:-none}"
  elif [[ $outcome == *"EVT ENABLE_OK"* ]]; then
    result a1_not_stuck_notified SKIP "$write | $outcome | adb_wifi_enabled=$v_after" "Android kept the value: network already trusted, no prompt on this image"
  else
    result a1_not_stuck_notified FAIL "ms=$oms | ${write:-no ENABLE_WRITE} | ${outcome:-no outcome EVT} | notified=${notified:-no} | adb_wifi_enabled=$v_after" "perm=$pg keeper_on: ${kline:-none}; evts: $(evt_brief "$mk")"
  fi

  # a2: the app's approval notification (id 2001)
  sleep 1
  sh_ dumpsys notification --noredact > "$OUT/dumps/notification-after-ensure.txt"
  local nrec; nrec=$(grep -m1 -E "NotificationRecord\(.*pkg=$PKG .*id=2001 " "$OUT/dumps/notification-after-ensure.txt" | sed -E 's/^ +//' | cut -c1-300)
  if [ -n "$nrec" ]; then result a2_approval_notification PASS "id=2001 present" "$nrec"
  elif [[ $outcome == *"EVT ENABLE_OK"* ]]; then result a2_approval_notification SKIP "no notification" "not needed: value stuck (trusted network)"
  else result a2_approval_notification FAIL "no $PKG id=2001 record in dumpsys notification" "records for pkg: $(grep -c "pkg=$PKG" "$OUT/dumps/notification-after-ensure.txt")"; fi

  # a3: Android's "Allow wireless debugging on this network?" prompt → tick "Always allow on this network", tap Allow
  local tp found=0 fallback="" found_ms t_tap="" xy ticked="" allow_xy=""
  tp=$(now)
  if ui_wait prompt 20000 'always allow on this network'; then found=1
  else
    fallback="prompt not visible within 20 s of the app's write; harness re-triggered it with settings put adb_wifi_enabled 1"
    sput global adb_wifi_enabled 1
    ui_wait prompt-retry 20000 'always allow on this network' && found=1
  fi
  found_ms=$(( $(now) - tp ))
  if [ "$found" = 1 ]; then
    shot a-system-prompt
    python3 "$HERE/ui.py" texts "$UI_XML" > "$OUT/dumps/prompt-texts.txt" 2>&1
    if xy=$(ui_find 'always allow on this network'); then tap $xy; fi
    sleep 1; ui_dump prompt-ticked
    ticked=$(python3 "$HERE/ui.py" checked "$UI_XML" 'always allow on this network' 2>/dev/null)
    if [ "$ticked" != true ] && xy=$(ui_find 'always allow on this network' --clickable); then
      tap $xy; sleep 1; ui_dump prompt-ticked2
      ticked=$(python3 "$HERE/ui.py" checked "$UI_XML" 'always allow on this network' 2>/dev/null)
    fi
    if allow_xy=$(ui_find '^allow$' --exact); then
      t_tap=$(now); tap $allow_xy
      result a3_system_prompt_ui PASS "prompt_found_after_ms=$found_ms always_allow_checked=${ticked:-?} tapped=Allow" "${fallback:-prompt raised by the app write itself}"
    else
      result a3_system_prompt_ui FAIL "prompt_found_after_ms=$found_ms always_allow_checked=${ticked:-?} Allow button not found" "harness: see dumps/prompt-texts.txt + $(basename "$UI_XML")"
    fi
  else
    shot a-no-prompt
    result a3_system_prompt_ui FAIL "no prompt within ${found_ms} ms (incl. harness re-trigger)" "adb_wifi_enabled=$(sget global adb_wifi_enabled); last dump $(basename "$UI_XML")"
  fi

  # a4: ms from the Allow tap until adb_wifi_enabled == 1, plus the app's lines
  if [ -n "$t_tap" ]; then
    if wait_setting global adb_wifi_enabled 1 30000 "$t_tap"; then
      local tap_ms=$WAIT_MS
      settle 1.5
      local applines; applines=$(evt_brief "$mk" ': EVT (ENABLE_OK|ALREADY_ON)')
      shot a-notification-shade-before
      sh_ cmd statusbar expand-notifications >/dev/null; sleep 1.5; shot a-notification-shade; sh_ cmd statusbar collapse >/dev/null
      local mk2; mk2=$(mark); bc ENSURE
      local re=""; wait_evt "$mk2" 'ALREADY_ON|ENABLE_OK|NOT_STUCK|BACKOFF|NO_PERMISSION' 15000 && re=$WAIT_LINE
      sh_ dumpsys notification --noredact > "$OUT/dumps/notification-after-allow.txt"
      local still; still=$(grep -cE "NotificationRecord\(.*pkg=$PKG .*id=2001 " "$OUT/dumps/notification-after-allow.txt")
      result a4_enabled_after_allow PASS "tap→adb_wifi_enabled=1 ms=$tap_ms | app lines since ENSURE: ${applines:-none} | follow-up ENSURE: ${re:-none}" "approval notification records after follow-up ENSURE: $still"
    else
      result a4_enabled_after_allow FAIL "adb_wifi_enabled=$WAIT_VAL ${WAIT_MS} ms after the Allow tap" "evts: $(evt_brief "$mk")"
    fi
  else
    result a4_enabled_after_allow SKIP "" "no Allow tap happened (see a3)"
  fi
  sh_ dumpsys adb > "$OUT/dumps/dumpsys-adb-after-a.txt" 2>&1

  # a5: final value after 5 s
  sleep 5
  local fin; fin=$(sget global adb_wifi_enabled)
  status_line after-a
  if [ "$fin" = 1 ]; then result a5_final_value PASS "adb_wifi_enabled=1 (5 s after a4)" "STATUS tls=$(field "$STATUS_LINE" tls) adbwifi=$(field "$STATUS_LINE" adbwifi)"
  else result a5_final_value FAIL "adb_wifi_enabled=${fin:-unset}" "evts: $(evt_brief "$mk")"; fi
}

# ================================================================= (d) external disable → back to 1 by itself
sec_d() {
  log "== (d) external disable"
  rnb d
  if [ "$HAS_WIFI" != 1 ]; then result d_external_disable SKIP "" "no Wi-Fi on this image"; return 0; fi
  local pre mk t0; pre=$(ensure_adbwifi_on)
  settle 2; mk=$(mark); t0=$(now)
  stim d_off "settings put global adb_wifi_enabled 0"
  if wait_setting global adb_wifi_enabled 1 60000 "$t0"; then
    local ms=$WAIT_MS oc="" held
    # the keeper verifies for up to 4 s that Android keeps the value; wait for its verdict, then check it still holds
    wait_evt "$mk" 'ENABLE_OK|NOT_STUCK|VERIFY_INTERRUPTED|WIFI_NOT_READY|BACKOFF|LOOP_GUARD|NO_WIFI|NO_PERMISSION' 45000 "$t0" && oc=$WAIT_LINE
    sleep 2; held=$(sget global adb_wifi_enabled)
    if [[ $oc == *"EVT ENABLE_OK"* ]] && [ "$held" = 1 ]; then
      result d_external_disable PASS "0→1 ms=$ms | keeper verdict: $oc | value 2 s after verdict=$held" "pre=$pre evts: $(evt_brief "$mk")"
    else
      result d_external_disable FAIL "0→1 ms=$ms but keeper verdict: ${oc:-none in 45 s} | value 2 s after=$held" "pre=$pre evts: $(evt_brief "$mk") | framework: $(adbdm_brief "$mk")"
    fi
    trc "$mk" d_off adb_wifi_off Keep_Wireless_debugging_on
    if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ]; then result t_adb_wifi_off PASS "$(lat) | actions=$(acts)" "built-in keeper macro fired by its adb_wifi_off trigger | $(brief_trc)"
    else result t_adb_wifi_off FAIL "trig=$(tf tr_trig) run=$(tf tr_run)" "value came back but not via TRIGGER type=adb_wifi_off → MACRO_RUN Keep_Wireless_debugging_on | $(brief_trc)"; fi
  else
    local ms=$WAIT_MS evts; evts=$(evt_brief "$mk")
    local fix; fix=$(ensure_adbwifi_on)
    result d_external_disable FAIL "still ${WAIT_VAL:-0} after $ms ms" "pre=$pre evts in window: ${evts:-none}; then $fix"
    trc "$mk" d_off adb_wifi_off Keep_Wireless_debugging_on
    result t_adb_wifi_off FAIL "trig=$(tf tr_trig) run=$(tf tr_run)" "$(brief_trc)"
  fi
}

# ================================================================= (c) Wi-Fi off/on → wlan0 IP + adb_wifi_enabled back to 1
sec_c() {
  log "== (c) Wi-Fi cycle"
  rnb c
  if [ "$HAS_WIFI" != 1 ]; then result c_wifi_cycle SKIP "" "no Wi-Fi on this image"; return 0; fi
  local pre mk t_off v_off ip_off t0 ip_ms="" adb_ms="" ip=""
  pre=$(ensure_adbwifi_on)
  settle 2; mk=$(mark)
  sh_ svc wifi disable >/dev/null; t_off=$(now)
  sleep 8
  v_off=$(sget global adb_wifi_enabled); ip_off=$(ipv4)
  t0=$(now); sh_ svc wifi enable >/dev/null
  while :; do
    if [ -z "$ip_ms" ]; then ip=$(ipv4); [ -n "$ip" ] && ip_ms=$(( $(now) - t0 )); fi
    if [ -z "$adb_ms" ] && [ "$(sget global adb_wifi_enabled)" = 1 ]; then adb_ms=$(( $(now) - t0 )); fi
    [ -n "$ip_ms" ] && [ -n "$adb_ms" ] && break
    (( $(now) - t0 >= 120000 )) && break
    sleep 0.25
  done
  settle 1
  local evts; evts=$(evt_brief "$mk")
  local meas="after 8 s off: adb_wifi_enabled=${v_off:-unset} wlan0=${ip_off:-none} | enable→wlan0 IPv4 ms=${ip_ms:-timeout} ($ip) | enable→adb_wifi_enabled=1 ms=${adb_ms:-timeout(120000)}"
  if [ -n "$ip_ms" ] && [ -n "$adb_ms" ]; then
    result c_wifi_cycle PASS "$meas" "pre=$pre evts: ${evts:-none}"
  else
    local fix=""; [ -n "$ip_ms" ] && fix=$(ensure_adbwifi_on)
    [ -z "$ip_ms" ] && HAS_WIFI=0
    result c_wifi_cycle FAIL "$meas" "pre=$pre evts in window: ${evts:-none} | framework: $(adbdm_brief "$mk") | then ${fix:-wifi did not come back}"
  fi
}

# ================================================================= (g) self-ADB pairing + no-computer setup
WD_ROUTE=""; DEV_ROUTE=""; WD_ADDR=""; WD_SHOT=""; PAIR_CODE=""; PAIR_IP=""; PAIR_PORT=""
WD_RE='use wireless debugging|pair device with pairing code'
DEV_RE='^(usb debugging|wireless debugging|use developer options|developer options)$'
navlog() { echo "[+$(( $(now) - T_START ))ms] $*" >> "$OUT/dumps/settings-nav.txt"; }
# Developer options. `development_settings_enabled=1` alone does not flip Settings' component aliases on API 30/34 (the
# intent resolves to DevelopmentSettingsDisabledActivity, which just finishes), so: enable the dashboard component, and
# if that is not enough, enable Developer options the user way (7 taps on Build number).
open_devopts() {
  local out i j k xy
  out=$(sh_ pm enable 'com.android.settings/.Settings\$DevelopmentSettingsDashboardActivity'); navlog "pm enable DevelopmentSettingsDashboardActivity: $out"
  for i in 1 2; do
    out=$(sh_ am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS --es :settings:fragment_args_key toggle_adb_wireless | paste -sd' ')
    navlog "devopts intent ($i): $out"
    if ui_wait "devopts-$i" 8000 "$DEV_RE" --exact; then
      if [ "$i" = 1 ]; then DEV_ROUTE=intent; else DEV_ROUTE="build-number x8 + intent"; fi
      navlog "Developer options visible via $DEV_ROUTE"; return 0
    fi
    [ "$i" = 2 ] && break
    out=$(sh_ am start -a android.settings.DEVICE_INFO_SETTINGS | paste -sd' '); navlog "about phone: $out"
    sleep 2
    local afail=0
    for j in 1 2 3 4 5 6; do
      ui_dump "about-$j" || { afail=$((afail + 1)); (( afail >= 2 )) && { navlog "About page: 2 failed dumps, retrying the devopts intent"; break; }; continue; }   # each failed dump costs ~37 s
      if xy=$(ui_find '^build number$' --exact); then
        for k in 1 2 3 4 5 6 7 8; do tap $xy; sleep 0.35; done
        sleep 1; shot g-build-number-taps; ui_dump about-tapped; navlog "tapped Build number 8x"; break
      fi
      swipe_up; sleep 1
    done
  done
  navlog "Developer options NOT reached"; return 1
}
open_wd_screen() { # → 0 when the Wireless debugging screen is up (UI_XML holds that dump)
  local i xy
  open_devopts || return 1
  for i in 1 2 3 4 5 6 7 8; do
    if ui_has "$WD_RE"; then WD_ROUTE="$DEV_ROUTE (already on Wireless debugging)"; return 0; fi
    if xy=$(ui_find '^wireless debugging$' --exact --avoid-checkable); then
      tap $xy
      if ui_wait wd 8000 "$WD_RE"; then WD_ROUTE="$DEV_ROUTE, devopts page $i"; navlog "Wireless debugging via $WD_ROUTE"; return 0; fi
      navlog "tapped Wireless debugging but its screen did not appear"; return 1
    fi
    swipe_up; sleep 1; ui_dump "devopts-scroll-$i" || true
  done
  navlog "Wireless debugging row not found in Developer options"; return 1
}
open_pair_dialog() { # → PAIR_CODE PAIR_IP PAIR_PORT (+ WD_ADDR); 0 on success
  local i j k xy info
  PAIR_CODE=""; PAIR_IP=""; PAIR_PORT=""
  ui_has "$WD_RE" 2>/dev/null || open_wd_screen || return 1
  [ -z "$WD_ADDR" ] && WD_ADDR=$(python3 "$HERE/ui.py" addr "$UI_XML" 2>/dev/null | tr ' ' ':')
  if [ -z "$WD_SHOT" ]; then shot g-wireless-debugging; WD_SHOT=1; fi
  for i in 1 2 3; do
    xy=""
    for k in 1 2 3 4; do  # the row can sit below the fold with clipped bounds -> scroll until it is tappable
      xy=$(ui_find '^pair device with pairing code$' --exact) && break
      xy=""; swipe_up; sleep 1; ui_dump "wd-scroll-$i-$k" || true
    done
    if [ -n "$xy" ]; then
      tap $xy
      for j in 1 2 3 4 5 6; do
        sleep 1
        ui_dump "pair-dialog-$i" || continue
        if info=$(python3 "$HERE/ui.py" pairinfo "$UI_XML" 2>/dev/null); then
          read -r PAIR_CODE PAIR_IP PAIR_PORT <<< "$info"; shot "g-pair-dialog-$i"; navlog "pairing dialog: $info"; return 0
        fi
      done
    fi
    ui_dump "wd-retry-$i"
    ui_has "$WD_RE" || open_wd_screen || return 1
  done
  return 1
}

sec_g() {
  log "== (g) self-ADB pairing (sdk $SDK)"
  local c mk t0 pre pr route="" nsd_note="" pair_line="" ms1 info
  if [ "$HAS_WIFI" != 1 ]; then
    for c in g1_pair g2_self_grant g3_shell; do result "$c" SKIP "" "no Wi-Fi: Wireless debugging / pairing unavailable"; done
  else
    pre=$(ensure_adbwifi_on)
    sh_ pm revoke "$PKG" "$WSS" >/dev/null; pr=$(perm_state)
    awake
    if ! open_pair_dialog; then
      shot g-pair-dialog-missing
      result g1_pair FAIL "pairing dialog not reached (route=${WD_ROUTE:-none})" "harness/UI: last dump $(basename "$UI_XML"); adb_wifi_enabled=$(sget global adb_wifi_enabled) pre=$pre"
      result g2_self_grant SKIP "" "needs g1"; result g3_shell SKIP "" "needs g1"
    else
      log "pairing dialog: code=$PAIR_CODE addr=$PAIR_IP:$PAIR_PORT connect_addr=$WD_ADDR route=$WD_ROUTE"
      settle 0.5; mk=$(mark); t0=$(now)
      bcb PAIR --es code "$PAIR_CODE"
      wait_evt "$mk" 'PAIR_OK|PAIR_FAIL|EKM_UNAVAILABLE' 30000 "$t0" && pair_line=$WAIT_LINE
      ms1=$WAIT_MS
      if [[ $pair_line == *"EVT EKM_UNAVAILABLE"* ]]; then
        result g1_pair SKIP "$pair_line (ms=$ms1)" "in-app pairing needs TLS keying-material export (Android 12+ / API 31); this is sdk $SDK. Tried once with the real code $PAIR_CODE."
        result g2_self_grant SKIP "" "needs g1 (EKM unavailable on sdk $SDK)"
        result g3_shell SKIP "" "needs g1 (EKM unavailable on sdk $SDK)"
        key BACK; sleep 1
      else
        if [[ $pair_line == *"EVT PAIR_OK"* ]]; then route=nsd; nsd_note="NSD (no port) → PAIR_OK in $ms1 ms"
        else
          nsd_note="NSD attempt (no port): ${pair_line:-no PAIR_OK/PAIR_FAIL within 30 s} (ms=$ms1)"
          ui_dump pair-dialog-recheck
          if info=$(python3 "$HERE/ui.py" pairinfo "$UI_XML" 2>/dev/null); then read -r PAIR_CODE PAIR_IP PAIR_PORT <<< "$info"
          else key BACK; sleep 1; open_pair_dialog || true; fi
          if [ -n "$PAIR_PORT" ]; then
            settle 0.5; local mk2; mk2=$(mark); t0=$(now)
            bcb PAIR --es code "$PAIR_CODE" --ei port "$PAIR_PORT"
            pair_line=""; wait_evt "$mk2" 'PAIR_OK|PAIR_FAIL|EKM_UNAVAILABLE' 30000 "$t0" && pair_line=$WAIT_LINE
            [[ $pair_line == *"EVT PAIR_OK"* ]] && route=port
          fi
        fi
        if [ -n "$route" ]; then
          PAIRED=1
          result g1_pair PASS "route=$route $pair_line (ms=$WAIT_MS)" "$nsd_note; dialog code=$PAIR_CODE addr=$PAIR_IP:$PAIR_PORT; connect addr=$WD_ADDR; nav=$WD_ROUTE; perm after revoke=$pr"
        else
          result g1_pair FAIL "${pair_line:-no PAIR_OK} (ms=$WAIT_MS)" "$nsd_note; dialog code=$PAIR_CODE addr=$PAIR_IP:$PAIR_PORT; nav=$WD_ROUTE; evts: $(evt_brief "$mk")"
        fi
        if [ "$PAIRED" = 1 ]; then
          local gl="" pnow; wait_evt "$mk" 'GRANT_OK|GRANT_FAIL' 40000 && gl=$WAIT_LINE
          pnow=$(perm_state)
          if [[ $gl == *"EVT GRANT_OK"* && $gl == *"route=self_adb"* && $pnow == true ]]; then
            result g2_self_grant PASS "$gl | dumpsys WRITE_SECURE_SETTINGS granted=$pnow" "perm before pairing=$pr"
          else
            result g2_self_grant FAIL "${gl:-no GRANT_OK/GRANT_FAIL within 40 s} | dumpsys granted=$pnow" "perm before pairing=$pr; evts: $(evt_brief "$mk" ': EVT (GRANT|TLS_PORT|PAIR|SHELL)')"
          fi
        else result g2_self_grant SKIP "" "needs g1"; fi
        shot g-after-pair
        ui_dump after-pair
        key BACK; sleep 0.5; key BACK; sleep 0.5
        if [ "$PAIRED" = 1 ]; then
          settle 0.5; mk=$(mark); t0=$(now); bcb SHELL_TEST --es cmd id
          local sl=""; wait_evt "$mk" 'SHELL_OK|SHELL_FAIL' 40000 "$t0" && sl=$WAIT_LINE
          if [[ $sl == *"EVT SHELL_OK"* && $sl == *"uid=2000(shell)"* ]]; then result g3_shell PASS "ms=$WAIT_MS $sl" ""
          else result g3_shell FAIL "${sl:-no SHELL_OK/SHELL_FAIL within 40 s} (ms=$WAIT_MS)" "evts: $(evt_brief "$mk")"; fi
        else result g3_shell SKIP "" "needs g1"; fi
      fi
    fi
  fi
  key HOME; sleep 0.5
  if [ "$(perm_state)" != true ]; then sh_ pm grant "$PKG" "$WSS" >/dev/null; log "harness re-granted WRITE_SECURE_SETTINGS (pm grant) for the remaining checks"; fi
  status_line after-g
}

# ================================================================= (f) fixed port 5555 (needs (g))
sec_f() {
  log "== (f) fixed port 5555"
  if [ "$PAIRED" != 1 ]; then
    result f1_fixed_port_app SKIP "" "needs (g) self-ADB pairing (g1 not PASS on sdk $SDK)"
    result f2_fixed_port_host SKIP "" "needs (g) self-ADB pairing"
    return 0
  fi
  local pre lb la mk t0 ok="" tl fs ms wt0 back_ms meas why=""
  pre=$(ensure_adbwifi_on); lb=$(listen5555)
  settle 0.5; mk=$(mark); t0=$(now)
  bcb FIXED_PORT_ON
  wait_evt "$mk" 'PORT5555_OK|PORT5555_FAIL' 60000 "$t0" && ok=$WAIT_LINE
  ms=$WAIT_MS
  # tcpip restarts adbd → the emulator's adb transport may drop
  wt0=$(now); timeout 120 adb wait-for-device; wait_boot 60000; back_ms=$(( $(now) - wt0 ))
  lc_ensure; awake; settle 1
  if [ -z "$ok" ]; then wait_evt "$mk" 'PORT5555_OK|PORT5555_FAIL' 5000 && ok=$WAIT_LINE; fi
  tl=$(evt_since "$mk" | grep -m1 ': EVT TCPIP_SENT' | brief)
  fs=$(evt_since "$mk" | grep -m1 ': EVT FIXED_PORT_SETTING' | brief)
  la=$(listen5555)
  meas="${fs:-no FIXED_PORT_SETTING} | ${tl:-no TCPIP_SENT} | ${ok:-no PORT5555_OK/FAIL in 60 s} (ms=$ms) | guest LISTEN :5555 before=$lb after=$la | adb transport ready ${back_ms} ms after"
  [[ $ok == *"state=already"* ]] && why="5555 already answered before tcpip (emulator adbd default listener) so no tcpip was sent"
  if [[ $ok == *"EVT PORT5555_OK"* ]] && { [ -n "$tl" ] || [[ $ok == *"state=already"* ]]; }; then
    result f1_fixed_port_app PASS "$meas" "$why"
  else
    result f1_fixed_port_app FAIL "$meas" "pre=$pre evts: $(evt_brief "$mk")"
  fi
  # f2: host side through an adb forward into the guest's tcp:5555
  local fw cn st="" sdk2 devs tc
  fw=$(timeout 20 adb forward tcp:15555 tcp:5555 2>&1 | paste -sd' ')
  cn=$(timeout 30 adb connect 127.0.0.1:15555 2>&1 | tr -d '\r' | paste -sd' ')
  tc=$(now)
  while :; do st=$(timeout 5 adb -s 127.0.0.1:15555 get-state 2>&1 | tr -d '\r'); [ "$st" = device ] && break; (( $(now) - tc >= 15000 )) && break; sleep 0.5; done
  sdk2=$(timeout 20 adb -s 127.0.0.1:15555 shell getprop ro.build.version.sdk 2>&1 | tr -d '\r' | paste -sd' ')
  devs=$(adb devices | tail -n +2 | paste -sd' ')
  timeout 15 adb disconnect 127.0.0.1:15555 >/dev/null 2>&1; timeout 15 adb forward --remove tcp:15555 >/dev/null 2>&1
  local meas2="forward: ${fw:-ok} | connect: $cn | state: $st | 127.0.0.1:15555 getprop ro.build.version.sdk → '$sdk2' | devices: $devs"
  local n2="guest tcp:5555 LISTEN before FIXED_PORT_ON: $lb"
  if [ "$sdk2" = "$SDK" ]; then result f2_fixed_port_host PASS "$meas2" "$n2"
  else result f2_fixed_port_host FAIL "$meas2" "expected '$SDK'; $n2"; fi
  status_line after-f
}

# ================================================================= (b) reboot → adb_wifi_enabled back to 1 without launching the app
sec_b() {
  log "== (b) reboot"
  rnb b
  local pre stb t_r tdown down=0 mk T0 boot_ms v0 bl fixed p5
  pre=$(sget global adb_wifi_enabled)
  status_line before-reboot; stb=$STATUS_LINE
  sh_ dumpsys adb > "$OUT/dumps/dumpsys-adb-pre-reboot.txt" 2>&1
  { echo "--- ls -la /data/misc/adb (shell view)"; sh_ ls -la /data/misc/adb/ 2>&1; } >> "$OUT/dumps/dumpsys-adb-pre-reboot.txt"
  local trust_pre; trust_pre=$(grep -aoE 'wifiAP bssid="[^"]+"' "$OUT/dumps/dumpsys-adb-pre-reboot.txt" | sort -u | paste -sd, -)
  lc_snapshot pre-reboot
  lc_stop
  t_r=$(now); timeout 30 adb reboot >/dev/null 2>&1
  tdown=$(now)
  while (( $(now) - tdown < 90000 )); do
    if [ "$(timeout 5 adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r\n')" != 1 ]; then down=1; break; fi
    sleep 0.5
  done
  timeout 300 adb wait-for-device
  lc_start; mk="$SEG:0"
  while :; do
    [ "$(sh_ getprop sys.boot_completed | tr -d '\n')" = 1 ] && break
    (( $(now) - t_r >= 600000 )) && break
    sleep 0.25
  done
  T0=$(now); boot_ms=$(( T0 - t_r ))
  if [ "$(sh_ getprop sys.boot_completed | tr -d '\n')" != 1 ]; then
    result b1_boot_restore FAIL "no boot_completed ${boot_ms} ms after adb reboot" ""
    result b2_boot_event SKIP "" "device did not boot"; result b3_status_after_boot SKIP "" "device did not boot"
    return 0
  fi
  v0=$(sget global adb_wifi_enabled)
  if [ "$HAS_WIFI" = 1 ]; then
    if wait_setting global adb_wifi_enabled 1 240000 "$T0"; then
      result b1_boot_restore PASS "boot_completed→adb_wifi_enabled=1 ms=$WAIT_MS (value at boot_completed=${v0:-unset})" "adb reboot→boot_completed ${boot_ms} ms; went_down=$down; pre-reboot=$pre; app not launched; keeper/engine: $(evt_brief "$mk" ': EVT (BOOT|APP_START|SERVICE_START|ALREADY_ON|ENABLE_WRITE|ENABLE_OK|NOT_STUCK|NO_PERMISSION|NO_WIFI|WIFI_READY|WIFI_NOT_READY|VERIFY_INTERRUPTED|BACKOFF|LOOP_GUARD|TRIGGER|MACRO_RUN)')"
    else
      # did the PLATFORM forget the "Always allow on this network" trust across the reboot?
      sh_ dumpsys adb > "$OUT/dumps/dumpsys-adb-after-boot.txt" 2>&1
      { echo "--- ls -la /data/misc/adb (shell view)"; sh_ ls -la /data/misc/adb/ 2>&1; } >> "$OUT/dumps/dumpsys-adb-after-boot.txt"
      local trust_post kserr prompt appr
      trust_post=$(grep -aoE 'wifiAP bssid="[^"]+"' "$OUT/dumps/dumpsys-adb-after-boot.txt" | sort -u | paste -sd, -)
      kserr=$(since "$mk" | grep -m1 'AdbDebuggingManager: Expected keyStore' | brief)
      prompt=$(since "$mk" | grep -m1 'WifiDebuggingActivity' | brief | cut -c1-160)
      appr=$(evt_since "$mk" | grep -m1 'EVT NEEDS_APPROVAL_NOTIFIED' | brief)
      local bss; bss=$(sh_ dumpsys wifi | grep -m1 -oiE 'BSSID: ?[0-9a-f]{2}(:[0-9a-f]{2}){5}')
      trust_post="${trust_post}"; kserr="${kserr}${bss:+ | current $bss}"
      if [ -n "$trust_pre" ] && [ -z "$trust_post" ] && [ -n "$prompt$appr" ]; then
        result b1_boot_restore SKIP "adb_wifi_enabled=${WAIT_VAL:-unset} ${WAIT_MS} ms after boot_completed | trusted APs before reboot: $trust_pre | after boot: none | ${kserr:-no keystore parse error logged} | system approval prompt: ${prompt:-none} | app: ${appr:-no NEEDS_APPROVAL line}" "the platform dropped its trusted-network list across the reboot (dumps/dumpsys-adb-pre-reboot.txt vs dumps/dumpsys-adb-after-boot.txt), so Android itself asks the user again; the app's write + approval notification is the correct response and 'comes back by itself' is impossible here; evts: $(evt_brief "$mk" ': EVT (ENABLE_WRITE|ENABLE_OK|NOT_STUCK|NEEDS_APPROVAL_NOTIFIED|WIFI_READY|WIFI_NOT_READY|VERIFY_INTERRUPTED|BACKOFF|NO_WIFI)' | cut -c1-500)"
      else
      result b1_boot_restore FAIL "adb_wifi_enabled=${WAIT_VAL:-unset} ${WAIT_MS} ms after boot_completed (value at boot_completed=${v0:-unset}; wlan0=$(ipv4))" "adb reboot→boot_completed ${boot_ms} ms; pre-reboot=$pre; app not launched; evts since boot: $(evt_brief "$mk") | framework: $(adbdm_brief "$mk") | trusted APs before reboot: ${trust_pre:-none}, after boot: ${trust_post:-none}"
      fi
    fi
  else
    result b1_boot_restore SKIP "adb reboot→boot_completed ${boot_ms} ms" "no Wi-Fi on this image"
  fi
  # BOOT_COMPLETED is delivered some seconds after sys.boot_completed -> allow 90 s from T0
  wait_evt "$mk" BOOT 90000 "$T0" 'action=(LOCKED_)?BOOT_COMPLETED'
  local bwait=$WAIT_MS
  bl=$(evt_brief "$mk" ': EVT BOOT ')
  if [[ $bl == *"action=LOCKED_BOOT_COMPLETED"* || $bl == *"action=BOOT_COMPLETED"* ]]; then result b2_boot_event PASS "$bl" "first BOOT seen ${bwait} ms after boot_completed"
  else result b2_boot_event FAIL "${bl:-no EVT BOOT} within ${bwait} ms of boot_completed" "all Fastmoor evts since boot: $(evt_brief "$mk")"; fi
  check_t_boot "$mk" "$T0"
  awake
  status_line after-reboot
  fixed=$(field "$STATUS_LINE" fixed); p5=$(field "$STATUS_LINE" p5555)
  if [[ $STATUS_LINE != *"EVT STATUS"* ]]; then result b3_status_after_boot FAIL "$STATUS_LINE" "no STATUS reply after reboot"
  elif [ "$fixed" = true ] && [ "$p5" != adb ] && [ "$p5" != auth ]; then
    result b3_status_after_boot FAIL "p5555=$p5 fixed=$fixed | $STATUS_LINE" "fixed-port setting is on but 5555 is not answering ADB after reboot; guest LISTEN :5555=$(listen5555); before reboot: $stb"
  else
    result b3_status_after_boot PASS "p5555=$p5 fixed=$fixed | $STATUS_LINE" "guest LISTEN :5555=$(listen5555); before reboot: $stb"
  fi
}

# ================================================================= (e) crash check over every logcat capture
sec_e() {
  log "== (e) crash check"
  if [ "$(timeout 10 adb get-state 2>/dev/null)" = device ]; then lc_snapshot final; fi
  lc_stop
  local c f a e b g
  c=$(python3 "$HERE/summarize.py" crash "$OUT")
  f=$(field "$c" fatal); a=$(field "$c" anr); e=$(field "$c" evt_crash); b=$(field "$c" crash_buffer); g=$(field "$c" bg_task_failed)
  if [ "$f" = 0 ] && [ "$a" = 0 ] && [ "$e" = 0 ] && [ "$b" = 0 ]; then
    result e_crash PASS "$c" "captures: $(ls "$OUT/logcat" | paste -sd' ')"
  else
    result e_crash FAIL "$c" "excerpts in crash-report.txt"
  fi
  [ "${g:-0}" != 0 ] && log "note: $g caught 'bg task failed' exceptions (see crash-report.txt)"
  return 0
}

# ================================================================= finish
finish() {
  [ "$FINISHED" = 1 ] && return 0
  FINISHED=1
  local p
  for p in "${BG_PIDS[@]}"; do kill "$p" 2>/dev/null; done
  lc_stop
  python3 "$HERE/summarize.py" events "$OUT" || true
  python3 "$HERE/summarize.py" json "$OUT" "$API" || true
  log "done in $(( $(now) - T_START )) ms"
  echo "===== results.tsv (api $API)"
  cat "$RES"
  if grep -q $'\tFAIL\t' "$RES"; then exit 1; fi
  exit 0
}
on_exit() {
  local rc=$?
  if [ "$FINISHED" != 1 ]; then
    result harness_abort FAIL "exit code $rc" "run_e2e.sh stopped early (see console.log)"
    sec_e; finish
  fi
}
trap on_exit EXIT

main() {
  if setup; then
    sec_a
    sec_d
    sec_c
    sec_g
    sec_f
    sec_f3
    sec_m
    sec_p2
    ui_after
    eng_cleanup
    sec_layout
    sec_b
    sec_upd
    nx_list
  fi
  sec_e
  finish
}
main
