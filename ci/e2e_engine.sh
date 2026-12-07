# shellcheck shell=bash
# Fastmoor emulator CI — macro-engine coverage, UI smoke, 5555-survives-Wi-Fi-off, not-exercisable list.
# Sourced by ci/run_e2e.sh (uses its helpers: result, sh_, sget/sput, bc/bcb, mark/since/evt_since/wait_evt, ui_*).
#
# Method: every test macro is imported with IMPORT_MACRO (MacroCodec JSON, base64). Each stimulus is sent in ONE
# `adb shell` call together with a logcat marker (`log -t FastmoorCI "STIM <tag>"`), so latencies are measured on the
# DEVICE logcat clock: STIM → EVT TRIGGER → EVT MACRO_RUN → last EVT of that run (summarize.py trace). Resulting device
# state is read back with settings/dumpsys after the run, never inferred from ok=true alone.

HTTP_PORT=8765; HTTP_DIR=""; HTTP_PID=""
# Keeper loop guard (vc2): 12 enable writes / 10 min → 15-min pause, also for adb_wifi_set and ENSURE force. The harness
# clears it (and the per-network backoff) between keeper-forcing sections so one section can't starve the next.
rnb() { local mk; settle 0.3; mk=$(mark); bc RESET_NET_BACKOFF; wait_evt "$mk" 'BACKOFF_RESET' 8000 >/dev/null 2>&1; echo "[+$(( $(now) - T_START ))ms] RESET_NET_BACKOFF before $1: ${WAIT_LINE:-no BACKOFF_RESET evt}" >> "$OUT/dumps/stimuli.txt"; }
ENG_IDS=()             # every imported CI macro id (deleted at the end, except boot/app_updated probes)
INT_MK=""; INT_T0=""; TOD_MK=""; TOD_TARGET=""
TRC=""; RUN_MK=""; IMP_LINE=""; ENG_PREP_NOTE=""; FOCUS=""; FOCUS_MS=0; MJ=""

# ---------------------------------------------------------------- macro JSON builders (all params are strings)
jstr() { local v=$1; v=${v//\\/\\\\}; v=${v//\"/\\\"}; printf '"%s"' "$v"; }
obj() { # <type> [key value]... → {"type":..,"params":{..}}
  local t=$1 p="" k v; shift
  while [ $# -ge 2 ]; do k=$1; v=$2; shift 2; p+="${p:+,}\"$k\":$(jstr "$v")"; done
  printf '{"type":"%s","params":{%s}}' "$t" "$p"
}
nobj() { local s; s=$(obj "$@"); printf '%s,"negate":true}' "${s%\}}"; }   # negated condition
arr() { local IFS=,; printf '[%s]' "$*"; }
L() { obj log text "$1"; }
TA() { arr "$(obj agent name "$1")"; }
# media volume index: 'cmd media_session volume' (API 31+ prints "volume is N in range [a..b]"); API 30 prints nothing
# there, so fall back to the STREAM_MUSIC block of dumpsys audio ("Current: 2 (speaker): N, ...").
music_vol() {
  local v; v=$(sh_ cmd media_session volume --stream 3 --get 2>/dev/null | grep -oE 'volume is [0-9]+ in range \[[0-9]+\.\.[0-9]+\]')
  if [ -n "$v" ]; then printf '%s' "$v"; return; fi
  v=$(sh_ dumpsys audio | awk '/^- STREAM_MUSIC:/{f=1;next} f&&/^- STREAM_/{exit} f&&/Max:/{mx=$2} f&&/Current:/{print "cur="$0" max="mx; exit}')
  local n; n=$(printf '%s' "$v" | grep -oE '\(speaker\): [0-9]+' | head -1 | grep -oE '[0-9]+$')
  [ -z "$n" ] && n=$(printf '%s' "$v" | sed -E 's/.*Current: *//' | grep -oE ': [0-9]+' | head -1 | tr -dc 0-9)
  [ -n "$n" ] && printf 'volume is %s in range [0..%s] (dumpsys audio)' "$n" "$(printf '%s' "$v" | grep -oE 'max=[0-9]+' | tr -dc 0-9)"
}
# ringer: external (AudioManager.getRingerMode) / internal (persisted as Settings.Global.mode_ringer) + zen_mode
ringer_state() {
  local d ex in; d=$(sh_ dumpsys audio | grep -m2 -E -- '- mode \((internal|external)\)')
  ex=$(printf '%s\n' "$d" | grep 'external' | grep -oE '[A-Z]+$'); in=$(printf '%s\n' "$d" | grep 'internal' | grep -oE '[A-Z]+$')
  printf 'external=%s internal=%s mode_ringer=%s zen_mode=%s' "${ex:-?}" "${in:-?}" "$(sget global mode_ringer)" "$(sget global zen_mode)"
}
mk_macro() { MJ="{\"id\":\"$1\",\"name\":\"$1\",\"enabled\":true,\"triggers\":$2,\"conds\":$3,\"condMode\":\"${5:-all}\",\"steps\":$4,\"createdAt\":0}"; }

# Every macro save runs AlarmTriggers.sync(); a save while the time_of_day alarm is due but not yet delivered re-arms it
# for tomorrow (APP BUG 3). Hold saves from 2.5 s before to 3.5 s after the target so t_time_of_day measures the trigger.
TOD_DUE_HOST=""
tod_quiet() {
  [ -z "$TOD_DUE_HOST" ] && return 0
  local d=$(( $(now) - TOD_DUE_HOST ))
  if (( d >= -2500 && d < 3500 )); then
    log "holding macro save for $(( 3500 - d )) ms around the time_of_day target (APP BUG 3)"
    echo "[+$(( $(now) - T_START ))ms] save held $(( 3500 - d )) ms around time_of_day target $TOD_TARGET" >> "$OUT/dumps/time-triggers.txt"
    sleep "$(awk -v ms=$(( 3500 - d )) 'BEGIN{printf "%.2f", ms/1000}')"
  fi
}
imp() { # <id> <triggers> <conds> <steps> [condMode] → IMP_LINE; 0 when MACRO_IMPORTED id=<id>
  local id=$1 b mk
  tod_quiet
  mk_macro "$@"
  printf '%s\n' "$MJ" >> "$OUT/dumps/macros.jsonl"
  if ! python3 -c 'import json,sys; json.loads(sys.argv[1])' "$MJ" 2>/dev/null; then IMP_LINE="harness: invalid JSON"; log "BAD JSON $id: $MJ"; return 1; fi
  b=$(printf '%s' "$MJ" | base64 -w0)
  mk=$(mark); bc IMPORT_MACRO --es b64 "$b"
  if wait_evt "$mk" 'MACRO_IMPORTED|MACRO_IMPORT_FAIL' 15000 "" "id=$id( |\$)|MACRO_IMPORT_FAIL"; then IMP_LINE=$WAIT_LINE; else IMP_LINE="no MACRO_IMPORTED/FAIL in 15 s"; fi
  ENG_IDS+=("$id")
  [[ $IMP_LINE == *"EVT MACRO_IMPORTED"* ]]
}
del_macro() { tod_quiet; bc DELETE_MACRO --es id "$1"; }

# stimulus + device-clock marker in ONE adb shell call
stim() {
  local tag=$1; shift
  echo "[+$(( $(now) - T_START ))ms] STIM $tag: $*" >> "$OUT/dumps/stimuli.txt"
  timeout "${STIM_T:-60}" adb shell "log -t FastmoorCI 'STIM $tag'; $*" 2>&1 | tr -d '\r' >> "$OUT/dumps/stimuli.txt"
}
stimb() { stim "$@" & BG_PIDS+=("$!"); }
# wait for the run of macro <id> to finish: its final `log end_<id>` step, or MACRO_SKIP / MACRO_ERROR for it
wait_end() { wait_evt "$1" 'LOG|MACRO_SKIP|MACRO_ERROR' "$3" "${4:-}" "text=end_$2( |\$)|MACRO_SKIP name=$2( |\$)|MACRO_ERROR name=$2( |\$)"; }
trc() { # <mark> <stim-tag|-> <trigger-type|-> <macro> → TRC
  since "$1" > "$OUT/dumps/.trace.tmp"
  local a=(--macro "$4"); [ "$2" != - ] && a+=(--stim "$2"); [ "$3" != - ] && a+=(--trigger "$3")
  TRC=$(python3 "$HERE/summarize.py" trace "$OUT/dumps/.trace.tmp" "${a[@]}")
  echo "$4 [$2]: $TRC" >> "$OUT/dumps/traces.txt"
}
run_agent() { # <id> [timeout_ms] → RUN_MK, TRC; 0 when the run finished (end log or skip)
  local id=$1 to=${2:-30000} t0 rc
  settle 0.3; RUN_MK=$(mark); t0=$(now)
  stimb "run_$id" "am broadcast -f 32 -n $RCV -a $PKG.action.RUN --es name $id >/dev/null"
  wait_end "$RUN_MK" "$id" "$to" "$t0"; rc=$?
  settle 0.4
  trc "$RUN_MK" "run_$id" agent "$id"
  return $rc
}
tf() { field "$TRC" "$1"; }                 # trace field
lat() { printf 'STIM→TRIGGER=%sms TRIGGER→MACRO_RUN=%sms run=%sms' "$(tf tr_s2t)" "$(tf tr_t2r)" "$(tf tr_dur)"; }
acts() { tf tr_actions; }
logs_() { tf tr_logs; }
brief_trc() { printf '%s' "${TRC#* || }"; }
focus() { sh_ dumpsys window | grep -m1 -E 'mCurrentFocus=' | sed -E 's/.*mCurrentFocus=//' | tr -d '\n'; }
wait_focus() { # <ERE> <timeout_ms> → FOCUS, FOCUS_MS
  local t0; t0=$(now)
  while :; do FOCUS=$(focus); FOCUS_MS=$(( $(now) - t0 ))
    printf '%s' "$FOCUS" | grep -qE "$1" && return 0
    (( FOCUS_MS >= $2 )) && return 1; sleep 0.3; done
}
java_hash_mod() { python3 - "$1" "$2" "$3" <<'P'
import sys
s, base, mod = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
h = 0
for ch in s.encode('utf-16-be').decode('utf-16-be'):
    h = (31 * h + ord(ch)) & 0xFFFFFFFF
if h >= 2**31: h -= 2**32
print(base + (h % mod))
P
}
adb_needed_skip() { # <check> <what> → SKIP row for an ADB-only action on an unpaired API, with the app's refusal measured
  result "$1" SKIP "app: $(acts) | $(brief_trc)" "needs the self-ADB link; sdk $SDK has no in-app pairing (EKM_UNAVAILABLE, see g1), so $2 cannot run — the app's refusal above is the measured behaviour"
}
kg_state() { # keyguard showing? (WindowManager / ActivityTaskManager KeyguardController dumps)
  { sh_ dumpsys window | grep -m2 -oE '(mKeyguardShowing|isKeyguardShowing|mShowingLockscreen|keyguardShowing)=[a-z]+'
    sh_ dumpsys activity activities | grep -m2 -oE '(mKeyguardShowing|keyguardShowing|mKeyguardGoingAway)=[a-z]+'; } | sort -u | paste -sd, -
}
tab_marker() { # page content that proves tab <Name> is the one showing
  case $1 in
    Macros) printf '%s' 'BUILT-IN MACRO|^Your macros$|^New macro$' ;;
    Status) printf '%s' '^Refresh status$' ;;
    Log) printf '%s' '^Copy all events$' ;;
    Setup) printf '%s' '[0-9]+ of [0-9]+ done|^Welcome to Fastmoor$' ;;
  esac
}
swipe_down() { timeout 15 adb shell input swipe $((SW / 2)) $((SH / 4)) $((SW / 2)) $((SH * 3 / 4)) 300 >/dev/null 2>&1; }
dismiss_sys_dialogs() { # system "<app> isn't responding" dialog over the screen (emulator load) → tap Wait; logged
  ui_has "isn't responding\$" || return 1
  local who xy; who=$(python3 "$HERE/ui.py" all "$UI_XML" "isn't responding\$" 2>/dev/null | head -1 | cut -d' ' -f6-)
  # another app (e.g. the launcher, whose ANR dialog comes straight back after Wait) → Close app; Fastmoor itself → Wait
  # (Fastmoor ANRs are still counted by e_crash from logcat "ANR in com.lulabs.fastmoor")
  local btn='^Close app$'; [[ $who == *Fastmoor* ]] && btn='^Wait$'
  if xy=$(ui_find "$btn" --exact) || xy=$(ui_find '^Wait$' --exact); then
    tap $xy; log "dismissed system dialog '$who' ($btn)"
    echo "[+$(( $(now) - T_START ))ms] $who → $btn ($(basename "$UI_XML"))" >> "$OUT/dumps/system-dialogs.txt"
    sleep 1.5; ui_dump sysdlg-after >/dev/null || true; return 0
  fi
  return 1
}
tab_go() { # <Name> <dump-name> → 0 when tab <Name>'s page content is visible (UI_XML = last dump); taps up to 3 times
  local t=$1 nm=${2:-tab-$1} xy i j
  for i in 1 2 3; do
    ui_dump "$nm-pre" >/dev/null || { sleep 1; continue; }
    dismiss_sys_dialogs && ui_dump "$nm-pre" >/dev/null
    xy=$(ui_find "^$t tab\$" --exact --clickable) || { sleep 1.5; continue; }
    tap $xy
    ui_wait "$nm" 5000 "$(tab_marker "$t")" && return 0
    # the page keeps its scroll position across tab switches: scroll back to the top and look again
    for j in 1 2 3; do swipe_down; sleep 0.7; ui_dump "$nm-top$j" >/dev/null && ui_has "$(tab_marker "$t")" && return 0; done
    dismiss_sys_dialogs || true
    log "tab_go $t: page marker not visible after tap $i"
  done
  return 1
}
open_fastmoor_tab() { # <Macros|Status|Log|Setup> → 0 when the tab's page is showing (UI_XML = dump after)
  sh_ am start -n "$PKG/.MainActivity" >/dev/null; sleep 1.5
  tab_go "$1" "fastmoor-$1-open"
}
ui_find_scroll() { # <name> <regex> [find args] → xy on stdout; scrolls the current page up to 6 times
  local name=$1 rx=$2 i xy; shift 2
  for i in 0 1 2 3 4 5 6; do
    if xy=$(ui_find "$rx" "$@"); then printf '%s' "$xy"; return 0; fi
    swipe_up; sleep 0.8; ui_dump "$name-scroll-$i" >/dev/null || true
  done
  return 1
}
shot_luma() { # <name> → screenshot png + mean luma of a RAW capture (stdout = luma only)
  shot "$1" >&2
  timeout 30 adb exec-out screencap > "$OUT/dumps/.cap.raw" 2>/dev/null
  python3 "$HERE/ui.py" rawluma "$OUT/dumps/.cap.raw" 2>/dev/null || echo unreadable
}

# ================================================================= static manifest guards (aapt2 on the runner)
k_manifest_guards() {
  local bt aapt tree
  bt=$(ls -d "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"/build-tools/*/ 2>/dev/null | sort -V | tail -1)
  aapt=""; [ -n "$bt" ] && [ -x "${bt}aapt2" ] && aapt="${bt}aapt2"
  if [ -z "$aapt" ]; then result k_receiver_guard SKIP "" "no aapt2 in the runner's Android SDK build-tools; the shell route is still exercised by every broadcast check"; return 0; fi
  tree="$OUT/dumps/manifest-xmltree.txt"
  "$aapt" dump xmltree --file AndroidManifest.xml "$APK" > "$tree" 2>&1
  local r; r=$(python3 - "$tree" <<'P'
import re, sys
txt = open(sys.argv[1], encoding="utf-8", errors="replace").read().splitlines()
blocks, cur = [], None
for ln in txt:
    m = re.match(r"(\s*)E: (\S+)", ln)
    if m:
        cur = {"el": m.group(2), "ind": len(m.group(1)), "a": {}}; blocks.append(cur); continue
    a = re.match(r"\s*A: (?:http://schemas.android.com/apk/res/android:)?([\w]+)(?:\(0x[0-9a-f]+\))?=(.*)", ln)
    if a and cur is not None:
        v = a.group(2).strip()
        v = re.sub(r' \(Raw: .*\)$', '', v).strip('"')
        cur["a"][a.group(1)] = v
def find(el, suffix):
    for b in blocks:
        if b["el"] == el and b["a"].get("name", "").endswith(suffix):
            return b["a"]
    return {}
ar = find("receiver", "AutomationReceiver"); sa = find("activity", "ShortcutActivity"); app = find("application", "") or next((b["a"] for b in blocks if b["el"] == "application"), {})
print(f"rcv_exported={ar.get('exported','?')} rcv_permission={ar.get('permission','none')} shortcut_exported={sa.get('exported','?')} shortcut_permission={sa.get('permission','none')} usesCleartextTraffic={app.get('usesCleartextTraffic','unset')} networkSecurityConfig={app.get('networkSecurityConfig','unset')}")
P
)
  local perm; perm=$(field "$r" rcv_permission)
  if [ "$perm" = android.permission.INSTALL_PACKAGES ]; then result k_receiver_guard PASS "$r" "AutomationReceiver needs INSTALL_PACKAGES (signature|privileged + shell) — ordinary apps can't send RUN/PAIR/…; the shell route is exercised by every broadcast in this job ($(basename "$aapt") dump xmltree → dumps/manifest-xmltree.txt)"
  elif [ "$perm" = android.permission.WRITE_SECURE_SETTINGS ]; then result k_receiver_guard FAIL "$r" "receiver still guarded by WRITE_SECURE_SETTINGS, which any app can be pm-granted (review P1)"
  else result k_receiver_guard FAIL "$r" "unexpected receiver guard"; fi
}

# ================================================================= UI smoke (first launch) + built-in keeper macro
ui_smoke_initial() {
  local first="" t xy tfound=() tmissing=() ctl=() miss=() sw_checked="" v
  ui_dump first-run
  dismiss_sys_dialogs && ui_dump first-run
  if ui_has 'run in the background|exact alarms|wireless debugging pairing|pair fastmoor|^setup$'; then first="Setup page content visible"; fi
  for t in Macros Status Log Setup; do
    if tab_go "$t" "tab-$t"; then
      sleep 0.5; shot "tab-$t-light"; tfound+=("$t")
      case $t in
        Macros)
          if ui_has '^Keep Wireless debugging on$' --exact; then
            sw_checked=$(python3 "$HERE/ui.py" checked "$UI_XML" '^Keep Wireless debugging on$' --exact 2>/dev/null)
            local cls; cls=$(python3 "$HERE/ui.py" all "$UI_XML" '^Keep Wireless debugging on$' --exact 2>/dev/null | awk '{print $5}' | grep -m1 -E 'Switch|CheckBox|Toggle' || echo none-checkable)
            ctl+=("switch(checked=$sw_checked,class=$cls)")
          else miss+=("switch 'Keep Wireless debugging on'"); fi
          if ui_find_scroll macros '^New macro$' --exact >/dev/null; then ctl+=("New macro"); else miss+=("New macro"); fi
          if ui_find_scroll macros '^Import macros$' --exact >/dev/null; then ctl+=("Import macros"); else miss+=("Import macros"); fi
          if ui_find_scroll macros '^Export macros$' --exact >/dev/null; then ctl+=("Export macros"); else miss+=("Export macros"); fi
          ;;
        Status) if ui_has '^Refresh status$' --exact; then ctl+=("Refresh status"); else miss+=("Refresh status"); fi ;;
        Log) if ui_has '^Copy all events$' --exact; then ctl+=("Copy all events"); else miss+=("Copy all events"); fi ;;
      esac
    else
      tmissing+=("$t")
      case $t in
        Macros) miss+=("switch 'Keep Wireless debugging on' (Macros page not reached)" "New macro" "Import macros" "Export macros") ;;
        Status) miss+=("Refresh status (Status page not reached)") ;;
        Log) miss+=("Copy all events (Log page not reached)") ;;
      esac
    fi
  done
  if [ ${#tmissing[@]} -eq 0 ]; then result ui_tabs PASS "found=${tfound[*]} (content-desc '<Name> tab'); first launch: ${first:-Setup content NOT detected}" "screenshots shots/tab-{Macros,Status,Log,Setup}-light.png"
  else result ui_tabs FAIL "found=${tfound[*]:-none} missing=${tmissing[*]}" "tabs located by content-desc '^<Name> tab\$'"; fi
  if [ ${#miss[@]} -eq 0 ]; then result ui_controls PASS "found: ${ctl[*]}" "located by text/content-desc in ui/*-tab-*.xml"
  else result ui_controls FAIL "found: ${ctl[*]:-none} | missing: ${miss[*]}" "see ui/ dumps"; fi
  status_line first-launch
  v=$(field "$STATUS_LINE" keeper)
  if [ "$v" = true ] && [ "$sw_checked" = true ]; then
    result k_builtin_keeper PASS "STATUS keeper=$v | Macros-tab switch 'Keep Wireless debugging on' checked=$sw_checked" "built-in keep_adb_wifi present and ON straight after install (before any broadcast)"
  else
    result k_builtin_keeper FAIL "STATUS keeper=${v:-?} | switch checked=${sw_checked:-not found}" "$STATUS_LINE"
  fi
  key HOME; sleep 0.5
}

# ================================================================= engine prerequisites (what Setup asks the user to do)
eng_prep() {
  local a0 a1 d0 d1
  d0=$(sh_ dumpsys deviceidle whitelist | grep -c "$PKG")
  sh_ cmd deviceidle whitelist +"$PKG" >/dev/null
  d1=$(sh_ dumpsys deviceidle whitelist | grep -c "$PKG")
  if [ "$SDK" -ge 31 ]; then
    a0=$(sh_ appops get "$PKG" SCHEDULE_EXACT_ALARM | head -1)
    sh_ appops set "$PKG" SCHEDULE_EXACT_ALARM allow >/dev/null
    a1=$(sh_ appops get "$PKG" SCHEDULE_EXACT_ALARM | head -1)
  else a0="n/a (sdk<31: exact alarms need no grant)"; a1=$a0; fi
  echo "setup-equivalent grants: battery whitelist before=$d0 after=$d1 | SCHEDULE_EXACT_ALARM before='$a0' after='$a1'" | tee -a "$OUT/dumps/device.txt"
  # LAN HTTP target for the http action: the emulator reaches the runner's loopback as 10.0.2.2
  HTTP_DIR=$(mktemp -d); printf 'fastmoor-http-ok' > "$HTTP_DIR/ci.txt"
  ( cd "$HTTP_DIR" && exec python3 -m http.server "$HTTP_PORT" --bind 127.0.0.1 ) > "$OUT/dumps/http-server.log" 2>&1 &
  HTTP_PID=$!; BG_PIDS+=("$HTTP_PID")
  sleep 1
  log "http server pid $HTTP_PID: $(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$HTTP_PORT/ci.txt" 2>&1) from the runner"
  ENG_PREP_NOTE="battery-optimisation whitelist=$d1 exact-alarm='${a1}'"
}

# ================================================================= time triggers (imported early, evaluated late)
eng_time_import() {
  local hms h m s tm
  imp t_interval "$(arr "$(obj interval minutes 1)")" '[]' "$(arr "$(L tick_interval)")" || true
  INT_MK=$(mark); INT_T0=$(now)
  echo "t_interval import: $IMP_LINE" >> "$OUT/dumps/time-triggers.txt"
  hms=$(sh_ date +%H:%M:%S | tr -d '\n'); local th; th=$(now); h=${hms%%:*}; m=${hms#*:}; m=${m%%:*}; s=${hms##*:}
  tm=$(( 10#$h * 60 + 10#$m + 1 )); (( 10#$s >= 40 )) && tm=$((tm + 1)); tm=$(( tm % 1440 ))
  TOD_TARGET=$(printf '%02d:%02d' $((tm / 60)) $((tm % 60)))
  imp t_tod "$(arr "$(obj time_of_day time "$TOD_TARGET" days 1234567)")" '[]' "$(arr "$(L tod_fired)")" || true
  TOD_MK=$(mark)
  # host-clock estimate of the target (device seconds until HH:MM:00); macro saves are held around it (tod_quiet)
  TOD_DUE_HOST=$(( th + ( (tm * 60 - (10#$h * 3600 + 10#$m * 60 + 10#$s) + 86400) % 86400 ) * 1000 ))
  echo "t_tod import at device $hms ($(sh_ date +%Z | tr -d '\n')) target=$TOD_TARGET: $IMP_LINE" >> "$OUT/dumps/time-triggers.txt"
  race_arm "$(( (tm + 1) % 1440 ))"
  log "time triggers: interval 1 min, time_of_day $TOD_TARGET (device now $hms)"
}
# t_alarm_due_save_race — reproduces APP BUG 3 on purpose: a time_of_day macro (t_race) one minute after t_tod, and an
# ON-DEVICE loop that waits for that HH:MM and then imports/deletes a dummy macro 3× (each save runs AlarmTriggers.sync())
# in the first ~0–2 s after the alarm is due. Fixed builds keep the due alarm (EVT ALARM_KEPT_DUE) and still fire once.
RACE_TARGET=""; RACE_MK=""; RACE_PID=""; RACE_DUE_HOST=""
race_arm() { # <minute-of-day>
  local tm=$1 b ic dc
  RACE_TARGET=$(printf '%02d:%02d' $((tm / 60)) $((tm % 60)))
  imp t_race "$(arr "$(obj time_of_day time "$RACE_TARGET" days 1234567)")" '[]' "$(arr "$(L race_fired)")" || true
  RACE_MK=$(mark); RACE_DUE_HOST=$(( TOD_DUE_HOST + 60000 ))
  echo "t_race import target=$RACE_TARGET: $IMP_LINE" >> "$OUT/dumps/time-triggers.txt"
  mk_macro ci_race_dummy "$(TA ci_race_dummy)" '[]' "$(arr "$(L race_dummy)")"; ENG_IDS+=(ci_race_dummy)
  b=$(printf '%s' "$MJ" | base64 -w0)
  ic="am broadcast -f 32 -n $RCV -a $PKG.action.IMPORT_MACRO --es b64 $b >/dev/null 2>&1"
  dc="am broadcast -f 32 -n $RCV -a $PKG.action.DELETE_MACRO --es id ci_race_dummy >/dev/null 2>&1"
  # burst window: from 1 s before the target until 2 s after it (device clock), one import or delete every ~20–30 ms
  local pre post; pre=$(printf '%02d:%02d:59' $(( (tm + 1439) % 1440 / 60 )) $(( (tm + 1439) % 1440 % 60 ))); post="$RACE_TARGET:02"
  ( timeout 400 adb shell "while [ \"\$(date +%H:%M:%S)\" != '$pre' ]; do sleep 0.05; done; log -t FastmoorCI 'STIM race_saves_start'; i=0; while [ \"\$(date +%H:%M:%S)\" != '$post' ] && [ \$i -lt 300 ]; do $ic; $dc; i=\$((i+1)); done; log -t FastmoorCI \"STIM race_saves_end cycles=\$i\"; date +%H:%M:%S" \
      > "$OUT/dumps/race.txt" 2>&1 ) &
  RACE_PID=$!
  log "race: t_race at $RACE_TARGET, on-device save loop armed (pid $RACE_PID)"
}
race_eval() {
  [ -z "$RACE_TARGET" ] && { result t_alarm_due_save_race SKIP "" "race not armed"; return 0; }
  local w=$(( RACE_DUE_HOST + 15000 - $(now) ))
  (( w > 0 )) && { log "waiting ${w} ms for the race target $RACE_TARGET"; sleep $(( w / 1000 + 1 )); }
  wait "$RACE_PID" 2>/dev/null || true
  since "$RACE_MK" > "$OUT/dumps/.race.tmp"
  local r; r=$(python3 - "$OUT/dumps/.race.tmp" "$RACE_TARGET" <<'PY'
import re, sys
lines = open(sys.argv[1], errors="replace").read().splitlines()
th, tm = sys.argv[2].split(":"); T = (int(th) * 3600 + int(tm) * 60) * 1000
def ts(l):
    m = re.match(r"\S+ (\d\d):(\d\d):(\d\d\.\d+) ", l)
    return None if not m else int((int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))) * 1000)
fires = [ts(l) for l in lines if re.search(r"EVT LOG text=race_fired( |$)", l)]
saves = [(ts(l), re.search(r"EVT (MACRO_IMPORTED|MACRO_DELETED) id=(\S+)", l).group(0)[4:]) for l in lines
         if re.search(r"EVT (MACRO_IMPORTED|MACRO_DELETED) id=", l)]
kept = [re.search(r"EVT ALARM_KEPT_DUE.*", l).group(0) for l in lines if "ALARM_KEPT_DUE macro=t_race" in l]
dup = [l for l in lines if "ALARM_DUP macro=t_race" in l]
trig = [ts(l) for l in lines if re.search(r"EVT TRIGGER type=time_of_day.*t_race", l)]
start = [ts(l) for l in lines if "STIM race_saves_start" in l]
f = fires[0] if fires else None
inwin = [x for x in saves if x[0] is not None and x[0] >= T and (f is None or x[0] < f)]
after = [x for x in saves if x[0] is not None and T <= x[0] <= T + 10000]
before = [x for x in saves if x[0] is not None and T - 1500 <= x[0] < T]
kept_ts = [ts(l) for l in lines if "ALARM_KEPT_DUE macro=t_race" in l]
def rel(x): return "-" if x is None else f"+{x - T}"
print(f"n={len(fires)}")
print(f"fire_ms={rel(f)}")
print(f"trigger_ms={rel(trig[0] if trig else None)}")
print(f"loop_start_ms={rel(start[0] if start else None)}")
print(f"saves_in_1.5s_before_due={len(before)} saves_0-10s_after_due={len(after)} first_save_after_due_ms={rel(after[0][0] if after else None)} saves_between_due_and_fire={len(inwin)}")
print("save_list=" + ",".join(f"{rel(x[0])}:{x[1]}" for x in after[:6]))
print(f"kept={len(kept)} first_kept={kept[0].replace(' ', '_') if kept else '-'} last_kept_to_fire_ms={(f - kept_ts[-1]) if (kept_ts and f is not None and kept_ts[-1] is not None) else '-'}")
print(f"dup={len(dup)}")
PY
)
  printf '%s\n' "$r" > "$OUT/dumps/race-eval.txt"
  local n fms sav fs kept dup sl tg ls
  n=$(printf '%s\n' "$r" | sed -n 's/^n=//p'); fms=$(printf '%s\n' "$r" | sed -n 's/^fire_ms=//p')
  tg=$(printf '%s\n' "$r" | sed -n 's/^trigger_ms=//p'); ls=$(printf '%s\n' "$r" | sed -n 's/^loop_start_ms=//p')
  sav=$(printf '%s\n' "$r" | grep '^saves_in_'); sl=$(printf '%s\n' "$r" | sed -n 's/^save_list=//p')
  kept=$(printf '%s\n' "$r" | grep '^kept='); dup=$(printf '%s\n' "$r" | sed -n 's/^dup=//p')
  local bf; bf=$(printf '%s' "$sav" | grep -oE 'saves_between_due_and_fire=[0-9]+' | cut -d= -f2)
  local m="target=$RACE_TARGET:00 race_fired n=${n:-0} at ${fms:-?} ms (TRIGGER ${tg:-?}) | on-device save loop started ${ls:-?} ms; $sav | ${kept} | ALARM_DUP=${dup:-0}"
  local note="saves (ms after due): ${sl:--}; device output: $(tr '\n' ' ' < "$OUT/dumps/race.txt" | cut -c1-80); dumps/race-eval.txt"
  if [ "${n:-0}" = 0 ]; then result t_alarm_due_save_race FAIL "$m" "time_of_day fire lost after macro saves right after the due time (APP BUG 3); $note"
  elif [ "${n:-0}" -ge 2 ]; then result t_alarm_due_save_race FAIL "$m" "macro ran ${n}× for one due time (duplicate delivery not suppressed); $note"
  elif [ "${bf:-0}" -ge 1 ] || [[ $kept != kept=0* ]]; then result t_alarm_due_save_race PASS "$m" "race exercised: ≥1 save landed between the due time and the delivery; $note"
  else result t_alarm_due_save_race SKIP "$m" "race window not hit: the alarm was delivered (${fms:-?} ms) before the first save (${sl%%:*} ms), so the due-but-undelivered path was not exercised; $note"
  fi
  del_macro t_race; del_macro ci_race_dummy
}
eng_time_eval() {
  local need=$(( 150000 - ($(now) - INT_T0) )) g n gaps first_ok=1 tl hms
  (( need > 0 )) && { log "waiting ${need} ms more for the 1-min interval trigger"; sleep $(( need / 1000 + 1 )); }
  since "$INT_MK" > "$OUT/dumps/.int.tmp"
  g=$(python3 "$HERE/summarize.py" gaps "$OUT/dumps/.int.tmp" 'Fastmoor: EVT LOG text=tick_interval( |$)')
  n=$(field "$g" n); gaps=$(field "$g" gaps_ms)
  local bad=0 x
  for x in ${gaps//,/ }; do [ "$x" = - ] && continue; if (( x < 50000 || x > 80000 )); then bad=1; fi; done
  local tr1; tr1=$(since "$INT_MK" | grep -m1 -E 'EVT TRIGGER type=interval' | brief)
  if [ "${n:-0}" -ge 2 ] && [ "$bad" = 0 ]; then result t_interval PASS "fires=$n spacing_ms=$gaps times=$(field "$g" times)" "first: ${tr1:-?}; window $(( ($(now) - INT_T0) / 1000 )) s since import; $ENG_PREP_NOTE"
  else
    # for every long gap: which macro saves (import/delete → AlarmTriggers.sync) happened after the fire was due?
    local lost; lost=$(python3 - "$OUT/dumps/.int.tmp" <<'PY'
import re, sys
def t(s):
    h, m, x = s.split(":"); return (int(h) * 3600 + int(m) * 60 + float(x)) * 1000
ticks, saves, kept = [], [], []
for ln in open(sys.argv[1], errors="replace"):
    m = re.match(r"\S+ (\d\d:\d\d:\d\d\.\d+) .*EVT (LOG text=tick_interval|MACRO_IMPORTED id=\S+|MACRO_DELETED id=\S+|ALARM_KEPT_DUE macro=t_interval\S* idx=\d+ late_ms=\d+(?: rearm=\w+)?)", ln)
    if not m: continue
    if "ALARM_KEPT_DUE" in m.group(2): kept.append((t(m.group(1)), m.group(1), m.group(2))); continue
    (ticks if "tick_interval" in m.group(2) else saves).append((t(m.group(1)), m.group(1), m.group(2)))
out = []
for a, b in zip(ticks, ticks[1:]):
    if b[0] - a[0] > 80000:
        due = a[0] + 60000
        s = [f"{x[1]} {x[2]}" for x in saves if due <= x[0] <= b[0]]
        k = [x for x in kept if a[0] < x[0] <= b[0]]
        out.append(f"gap {a[1]}→{b[1]} (due ≈{int(due - a[0])} ms after the previous fire): saves after due: {len(s)} (" + ("; ".join(s[:3]) or "none") + f") ALARM_KEPT_DUE×{len(k)}" + (f" last {k[-1][1]} {k[-1][2].split()[-1]}" if k else "") + (" → APP BUG 5 (each save re-arms the kept due alarm)" if any("rearm=false" not in x[2] for x in k) else (" (kept due alarm not re-armed — 0.2.0 APP BUG 5 fix active)" if k else "")))
print(" | ".join(out))
PY
)
    result t_interval FAIL "fires=${n:-0} spacing_ms=${gaps:--}" "expected ≥2 fires ~60 s apart within $(( ($(now) - INT_T0) / 1000 )) s; ${lost:+$lost; }first TRIGGER: ${tr1:-none}; $ENG_PREP_NOTE"
  fi
  # time_of_day: fire time vs target HH:MM:00 (device clock)
  tl=$(since "$TOD_MK" | grep -m1 -E 'Fastmoor *: EVT LOG text=tod_fired( |$)')
  if [ -z "$tl" ]; then
    hms=$(sh_ date +%H:%M:%S | tr -d '\n')
    result t_time_of_day FAIL "no LOG text=tod_fired (target $TOD_TARGET, device now $hms)" "trigger lines: $(since "$TOD_MK" | grep -E 'EVT TRIGGER type=time_of_day' | brief | head -2 | paste -sd'|'); $ENG_PREP_NOTE"
  else
    local ft; ft=$(printf '%s' "$tl" | awk '{print $2}')
    local d; d=$(python3 -c "
import sys
f=sys.argv[1]; t=sys.argv[2]
h,m,s=f.split(':'); s=float(s)
fs=int(h)*3600+int(m)*60+s; th,tm=t.split(':'); ts=int(th)*3600+int(tm)*60
print(int(round((fs-ts)*1000)))" "$ft" "$TOD_TARGET")
    if (( d >= 0 && d <= 60000 )); then result t_time_of_day PASS "target=$TOD_TARGET:00 fired=$ft delay_ms=$d" "$(printf '%s' "$tl" | brief)"
    else result t_time_of_day FAIL "target=$TOD_TARGET:00 fired=$ft delay_ms=$d" "outside 0–60 s"; fi
  fi
  del_macro t_interval; del_macro t_tod
  race_eval
}

# ================================================================= constraints: one passing + one failing macro each
cond_pair() { # <check> <pass-conds-json> <fail-conds-json> <note>
  local c=$1 pc=$2 fc=$3 note=$4 p_ok=0 f_ok=0 pm fm
  imp "cp_$c" "$(TA "cp_$c")" "$pc" "$(arr "$(L "end_cp_$c")")" || true
  local pimp=$IMP_LINE
  imp "cf_$c" "$(TA "cf_$c")" "$fc" "$(arr "$(L "end_cf_$c")")" || true
  run_agent "cp_$c" 20000
  [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *"end_cp_$c"* ]] && p_ok=1
  pm="pass-macro: run=$(tf tr_run) skip=$(tf tr_skip) logs=$(logs_) TRIGGER→MACRO_RUN=$(tf tr_t2r)ms"
  run_agent "cf_$c" 20000
  [ "$(tf tr_skip)" = constraints ] && [ "$(tf tr_run)" = 0 ] && f_ok=1
  fm="fail-macro: run=$(tf tr_run) skip=$(tf tr_skip) TRIGGER→MACRO_SKIP=$(tf tr_t2r)ms"
  if [ "$p_ok" = 1 ] && [ "$f_ok" = 1 ]; then result "cond_$c" PASS "$pm | $fm" "$note"
  else result "cond_$c" FAIL "$pm | $fm" "$note; import: $pimp / $IMP_LINE; $(brief_trc)"; fi
  del_macro "cp_$c"; del_macro "cf_$c"
}
sec_m_constraints() {
  log "== (m) constraints"
  local hms h m now_m f1 t1 f2 t2 dow notdow
  hms=$(sh_ date +%H:%M:%S | tr -d '\n'); h=${hms%%:*}; m=${hms#*:}; m=${m%%:*}; now_m=$(( 10#$h * 60 + 10#$m ))
  hm() { printf '%02d:%02d' $(( ($1 % 1440 + 1440) % 1440 / 60 )) $(( ($1 % 1440 + 1440) % 1440 % 60 )); }
  f1=$(hm $((now_m - 60))); t1=$(hm $((now_m + 60))); f2=$(hm $((now_m + 120))); t2=$(hm $((now_m + 180)))
  cond_pair time_between "$(arr "$(obj time_between from "$f1" to "$t1")")" "$(arr "$(obj time_between from "$f2" to "$t2")")" \
    "device time $hms; pass window $f1–$t1, fail window $f2–$t2"
  dow=$(sh_ date +%u | tr -d '\n'); notdow=$(printf '1234567' | tr -d "$dow")
  cond_pair days_of_week "$(arr "$(obj days_of_week days "$dow")")" "$(arr "$(obj days_of_week days "$notdow")")" \
    "device ISO weekday $dow; pass days=$dow fail days=$notdow"
  if [ "$HAS_WIFI" = 1 ]; then
    cond_pair wifi_connected "$(arr "$(obj wifi_connected)")" "$(arr "$(nobj wifi_connected)")" "on AndroidWifi: pass = On Wi-Fi (any), fail = NOT On Wi-Fi (negate)"
  else result cond_wifi_connected SKIP "" "no Wi-Fi on this image"; fi
  # charging: pass while AC is (fake-)plugged, fail while unplugged
  sh_ dumpsys battery set ac 1 >/dev/null
  imp cp_charging "$(TA cp_charging)" "$(arr "$(obj charging)")" "$(arr "$(L end_cp_charging)")" || true
  imp cf_charging "$(TA cf_charging)" "$(arr "$(obj charging)")" "$(arr "$(L end_cf_charging)")" || true
  run_agent cp_charging 20000; local pr=$(tf tr_run) pl=$(logs_)
  sh_ dumpsys battery unplug >/dev/null; sleep 1.5
  run_agent cf_charging 20000; local fs=$(tf tr_skip)
  sh_ dumpsys battery set ac 1 >/dev/null
  if [ "$pr" = 1 ] && [[ $pl == *end_cp_charging* ]] && [ "$fs" = constraints ]; then
    result cond_charging PASS "plugged (dumpsys battery set ac 1): run=$pr logs=$pl | unplugged (dumpsys battery unplug): skip=$fs" "same constraint {charging}, device state flipped between the two runs"
  else result cond_charging FAIL "plugged: run=$pr logs=$pl | unplugged: skip=$fs" "$(brief_trc)"; fi
  del_macro cp_charging; del_macro cf_charging
  sh_ dumpsys battery reset >/dev/null
  local lvl; lvl=$(sh_ dumpsys battery | grep -m1 -E '^ *level:' | tr -dc '0-9')
  cond_pair battery_level "$(arr "$(obj battery_level op gt level 5)")" "$(arr "$(obj battery_level op lt level 5)")" \
    "battery level (dumpsys, after reset)=$lvl; pass >5, fail <5"
  cond_pair screen_on "$(arr "$(obj screen_on)")" "$(arr "$(nobj screen_on)")" "screen on: pass = Screen on, fail = NOT Screen on (negate)"
  imp cv_set "$(TA cv_set)" '[]' "$(arr "$(obj set_var name ci_flag op set value on)" "$(L end_cv_set)")" || true
  run_agent cv_set 15000
  cond_pair variable "$(arr "$(obj variable name ci_flag op eq value on)")" "$(arr "$(obj variable name ci_flag op eq value off)")" \
    "ci_flag set to 'on' by macro cv_set ($(acts)); pass eq on, fail eq off"
  del_macro cv_set
  sput global fastmoor_ci_cond 7
  cond_pair setting_value "$(arr "$(obj setting_value ns global key fastmoor_ci_cond op eq value 7)")" "$(arr "$(obj setting_value ns global key fastmoor_ci_cond op gt value 9)")" \
    "global fastmoor_ci_cond=$(sget global fastmoor_ci_cond); pass eq 7, fail gt 9"
}

# ================================================================= triggers
trig_check() { # <check> <macro> <trigger-type> <mark> <stim-tag> <wait_ms> <note> → result row
  local c=$1 id=$2 ty=$3 mk=$4 tag=$5 to=$6 note=$7
  wait_end "$mk" "$id" "$to"; settle 0.3
  trc "$mk" "$tag" "$ty" "$id"
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *"end_$id"* ]]; then
    result "$c" PASS "$(lat)" "$note | $(brief_trc)"
  else result "$c" FAIL "trig=$(tf tr_trig) run=$(tf tr_run) skip=$(tf tr_skip) $(lat)" "$note | $(brief_trc) | evts: $(evt_brief "$mk" ': EVT (TRIGGER|MACRO|SERVICE|NET)' | cut -c1-600)"; fi
}
sec_m_triggers() {
  log "== (m) triggers"
  local mk t0 v
  # agent (positive + unmatched name)
  imp t_agent "$(TA t_agent)" '[]' "$(arr "$(L end_t_agent)")" || true
  run_agent t_agent 20000
  local ag; ag=$(evt_since "$RUN_MK" | grep -m1 'EVT AGENT_RUN' | brief)
  settle 0.3; mk=$(mark); bc RUN --es name ci_no_such_macro; wait_evt "$mk" AGENT_RUN 10000
  local neg=$WAIT_LINE
  if [ "$(tf tr_run)" = 1 ] && [[ $ag == *"matched=true"* ]] && [[ $neg == *"matched=false"* ]]; then
    result t_agent PASS "$(lat) | $ag" "unmatched name → $neg"
  else result t_agent FAIL "run=$(tf tr_run) | ${ag:-no AGENT_RUN}" "unmatched → ${neg:-none}; $(brief_trc)"; fi
  # shortcut: since 0.1.0 (vc2) a shortcut intent must carry the macro's random token (only the pinned shortcut has it).
  # Measured security property: the exported trampoline WITHOUT the token is refused and the macro does not run.
  imp t_short "$(arr "$(obj shortcut label CIshort)")" '[]' "$(arr "$(L end_t_short)")" || true
  settle 0.3; mk=$(mark); t0=$(now)
  stim t_short "am start -n $PKG/.ShortcutActivity -a com.lulabs.fastmoor.action.SHORTCUT --es macro_id t_short >/dev/null"
  local sk=""; wait_evt "$mk" MACRO_SKIP 10000 "$t0" 'reason=bad_shortcut_token' && sk=$WAIT_LINE
  local skms=$WAIT_MS; sleep 2
  local ran; ran=$(evt_since "$mk" | grep -cE 'EVT (MACRO_RUN name=t_short( |$)|LOG text=end_t_short( |$))')
  if [[ $sk == *"reason=bad_shortcut_token"* ]] && [ "$ran" = 0 ]; then
    result t_shortcut_no_token_refused PASS "tokenless am start → $(printf '%s' "$sk" | brief) (${skms}ms); MACRO_RUN/end log lines for t_short: 0" "positive path (pinned shortcut WITH its per-macro token) not exercisable: the token lives only in the app's private prefs + the pinned ShortcutInfo; manual runs covered by the RUN broadcast (t_agent)"
  else result t_shortcut_no_token_refused FAIL "skip=${sk:-none} | t_short ran lines=$ran" "expected EVT MACRO_SKIP id=t_short reason=bad_shortcut_token and no run; evts: $(evt_brief "$mk" ': EVT (TRIGGER|MACRO|LOG)' | cut -c1-500)"; fi
  # setting_changed: one macro, three tables
  local hv; hv=$(sget system haptic_feedback_enabled); [ -z "$hv" ] && hv=1
  imp t_set "$(arr "$(obj setting_changed ns global key fastmoor_ci_trig)" "$(obj setting_changed ns secure key fastmoor_ci_trig)" "$(obj setting_changed ns system key haptic_feedback_enabled)")" '[]' "$(arr "$(L end_t_set)")" || true
  sput global fastmoor_ci_trig 0; sput secure fastmoor_ci_trig 0; sleep 1
  local sub=() okc=0 ns k val
  for ns in global secure system; do
    k=fastmoor_ci_trig; val=$RANDOM; [ $ns = system ] && { k=haptic_feedback_enabled; val=$((1 - hv)); }
    settle 1.6; mk=$(mark)
    stim "set_$ns" "settings put $ns $k $val"
    wait_end "$mk" t_set 15000; settle 0.3; trc "$mk" "set_$ns" setting_changed t_set
    sub+=("$ns/$k=$val: trig=$(tf tr_trig) run=$(tf tr_run) $(lat)")
    [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && okc=$((okc + 1))
  done
  sput system haptic_feedback_enabled "$hv"
  if [ $okc = 3 ]; then result t_setting_changed PASS "${sub[*]}" "one macro with 3 setting_changed triggers (blank value = any change)"
  else result t_setting_changed FAIL "${sub[*]}" "$okc/3 tables fired; $(brief_trc)"; fi
  del_macro t_set
  # power
  imp t_pdis "$(arr "$(obj power_disconnected)")" '[]' "$(arr "$(L end_t_pdis)")" || true
  imp t_pcon "$(arr "$(obj power_connected)")" '[]' "$(arr "$(L end_t_pcon)")" || true
  sh_ dumpsys battery set ac 1 >/dev/null; sleep 2
  mk=$(mark); stim pdis "dumpsys battery unplug"
  trig_check t_power_disconnected t_pdis power_disconnected "$mk" pdis 20000 "dumpsys battery unplug"
  sleep 1.6; mk=$(mark); stim pcon "dumpsys battery set ac 1"
  trig_check t_power_connected t_pcon power_connected "$mk" pcon 20000 "dumpsys battery set ac 1"
  del_macro t_pdis; del_macro t_pcon
  # battery_level crossings
  imp t_blow "$(arr "$(obj battery_level op below level 30)")" '[]' "$(arr "$(L end_t_blow)")" || true
  imp t_bhigh "$(arr "$(obj battery_level op above level 60)")" '[]' "$(arr "$(L end_t_bhigh)")" || true
  stim bat50 "dumpsys battery set level 50"; sleep 3
  mk=$(mark); stim bat20 "dumpsys battery set level 20"
  trig_check t_battery_below t_blow battery_level "$mk" bat20 20000 "level 50→20 crosses 'below 30'"
  if since "$mk" | grep -q 'EVT MACRO_RUN name=t_bhigh'; then result t_battery_exclusive FAIL "t_bhigh (above 60) also ran on 50→20" ""; fi
  sleep 1.6; mk=$(mark); stim bat80 "dumpsys battery set level 80"
  trig_check t_battery_above t_bhigh battery_level "$mk" bat80 20000 "level 20→80 crosses 'above 60'"
  del_macro t_blow; del_macro t_bhigh
  sh_ dumpsys battery reset >/dev/null; sh_ dumpsys battery set ac 1 >/dev/null; sleep 0.5; sh_ dumpsys battery reset >/dev/null
  # screen off / on / unlocked
  imp t_soff "$(arr "$(obj screen_off)")" '[]' "$(arr "$(L end_t_soff)")" || true
  imp t_son "$(arr "$(obj screen_on)")" '[]' "$(arr "$(L end_t_son)")" || true
  imp t_unl "$(arr "$(obj unlocked)")" '[]' "$(arr "$(L end_t_unl)")" || true
  local lkd0; lkd0=$(sh_ cmd lock_settings get-disabled 2>/dev/null | tr -dc 'a-z')
  # make sure an (insecure, swipe) keyguard exists: USER_PRESENT is only sent when a keyguard is dismissed
  sh_ cmd lock_settings set-disabled false >/dev/null 2>&1
  sh_ svc power stayon false >/dev/null; sleep 1
  mk=$(mark); stim soff "input keyevent KEYCODE_SLEEP"
  sleep 1; local wf; wf=$(sh_ dumpsys power | grep -m1 -oE 'mWakefulness=[A-Za-z]+')
  trig_check t_screen_off t_soff screen_off "$mk" soff 15000 "input keyevent KEYCODE_SLEEP → $wf"
  sleep 2; local mku; mku=$(mark); mk=$mku; stim son "input keyevent KEYCODE_WAKEUP"
  trig_check t_screen_on t_son screen_on "$mk" son 15000 "input keyevent KEYCODE_WAKEUP"
  sleep 1; local kg kga; kg=$(kg_state)
  stim unl "wm dismiss-keyguard; input swipe $((SW / 2)) $((SH * 7 / 8)) $((SW / 2)) $((SH / 4)) 250; input keyevent 82"
  sleep 1.5; kga=$(kg_state)
  # was ACTION_USER_PRESENT broadcast, by whom, and to which receivers? (broadcast history)
  sh_ dumpsys activity broadcasts history > "$OUT/dumps/broadcasts-history-unlock.txt" 2>&1
  grep -n -A40 'android.intent.action.USER_PRESENT' "$OUT/dumps/broadcasts-history-unlock.txt" | head -240 > "$OUT/dumps/user-present-broadcasts.txt"
  local upc; upc=$(grep -m1 -oE '(callerApp|caller)=[^ ]+( [^ ]+)?|callerPackage=[^ ]+' "$OUT/dumps/user-present-broadcasts.txt" | head -1)
  local upr; upr=$(grep -c "$PKG" "$OUT/dumps/user-present-broadcasts.txt")
  local unote="wake + wm dismiss-keyguard + swipe-up + MENU; lock_settings disabled before=${lkd0:-?} (set false for this test); keyguard after wake: ${kg:-?}; after dismiss: ${kga:-?}; USER_PRESENT in broadcast history: $(grep -c 'USER_PRESENT' "$OUT/dumps/user-present-broadcasts.txt") line(s), ${upc:-caller not shown}, lines naming $PKG: $upr (dumps/user-present-broadcasts.txt); latency measured from the WAKEUP stimulus"
  wait_end "$mku" t_unl 15000; settle 0.3; trc "$mku" son unlocked t_unl
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *end_t_unl* ]]; then result t_unlocked PASS "$(lat)" "$unote | $(brief_trc)"
  elif [[ -n $kg && $kg != *true* ]]; then result t_unlocked SKIP "trig=$(tf tr_trig) run=$(tf tr_run) | keyguard after wake: ${kg:-?}" "no keyguard was showing after KEYCODE_WAKEUP on this image (even with lock_settings set-disabled false), so Android sends no ACTION_USER_PRESENT to anyone — the trigger can't be stimulated here; $unote"
  else result t_unlocked FAIL "trig=$(tf tr_trig) run=$(tf tr_run) skip=$(tf tr_skip) $(lat)" "$unote | $(brief_trc) | evts: $(evt_brief "$mku" ': EVT (TRIGGER|MACRO|SERVICE)' | cut -c1-500)"; fi
  [ -n "$lkd0" ] && sh_ cmd lock_settings set-disabled "$lkd0" >/dev/null 2>&1
  awake; del_macro t_soff; del_macro t_son; del_macro t_unl
  # Wi-Fi: disconnected / connected / network_changed
  if [ "$HAS_WIFI" = 1 ]; then
    rnb t_wifi; ensure_adbwifi_on >/dev/null
    imp t_wdis "$(arr "$(obj wifi_disconnected)")" '[]' "$(arr "$(L end_t_wdis)")" || true
    imp t_wcon "$(arr "$(obj wifi_connected)")" '[]' "$(arr "$(L end_t_wcon)")" || true
    imp t_net "$(arr "$(obj network_changed transport any)")" '[]' "$(arr "$(L end_t_net)")" || true
    sleep 1; mk=$(mark); stim woff "svc wifi disable"
    trig_check t_wifi_disconnected t_wdis wifi_disconnected "$mk" woff 25000 "svc wifi disable"
    wait_end "$mk" t_net 10000; trc "$mk" woff network_changed t_net; local n1="off: trig=$(tf tr_trig) run=$(tf tr_run) $(lat)"
    sleep 2; mk=$(mark); stim won "svc wifi enable"
    trig_check t_wifi_connected t_wcon wifi_connected "$mk" won 45000 "svc wifi enable"
    wait_end "$mk" t_net 15000; trc "$mk" won network_changed t_net; local n2="on: trig=$(tf tr_trig) run=$(tf tr_run) $(lat)"
    if [[ $n1 == *"run=1"* && $n2 == *"run=1"* ]]; then result t_network_changed PASS "$n1 | $n2" "network_changed transport=any"
    else result t_network_changed FAIL "$n1 | $n2" "$(brief_trc)"; fi
    del_macro t_wdis; del_macro t_wcon; del_macro t_net
    wait_setting global adb_wifi_enabled 1 60000; log "after Wi-Fi trigger cycle: adb_wifi_enabled=$WAIT_VAL after $WAIT_MS ms"
    ensure_adbwifi_on >/dev/null
  else
    for v in t_wifi_disconnected t_wifi_connected t_network_changed; do result $v SKIP "" "no Wi-Fi on this image"; done
  fi
}

# ================================================================= actions (resulting device state read back)
act1() { # <id> <steps-json-without-end> [timeout_ms] → imports + runs; TRC
  imp "$1" "$(TA "$1")" '[]' "${2%]},$(L "end_$1")]" || true
  run_agent "$1" "${3:-30000}"
}
sec_m_actions() {
  log "== (m) actions"
  local pre post g s y gv sv yv m1 m2 a b ok
  # --- settings_put (global / secure / system)
  gv="g$RANDOM"; sv="s$RANDOM"; y=$(sget system haptic_feedback_enabled); [ -z "$y" ] && y=1; yv=$((1 - y))
  act1 x_settings_put "$(arr "$(obj settings_put ns global key fastmoor_ci_sp value "$gv")" "$(obj settings_put ns secure key fastmoor_ci_sp value "$sv")" "$(obj settings_put ns system key haptic_feedback_enabled value "$yv")")"
  g=$(sget global fastmoor_ci_sp); s=$(sget secure fastmoor_ci_sp); post=$(sget system haptic_feedback_enabled)
  if [ "$g" = "$gv" ] && [ "$s" = "$sv" ] && [ "$post" = "$yv" ] && [[ $(acts) == settings_put:true,settings_put:true,settings_put:true* ]]; then
    result x_settings_put PASS "global fastmoor_ci_sp=$g secure fastmoor_ci_sp=$s system haptic_feedback_enabled $y→$post | $(acts)" "$(brief_trc)"
  else result x_settings_put FAIL "want g=$gv s=$sv sys=$yv | got g=$g s=$s sys=$post | $(acts)" "$(brief_trc)"; fi
  sput system haptic_feedback_enabled "$y"
  # --- screen_timeout
  pre=$(sget system screen_off_timeout)
  act1 x_timeout "$(arr "$(obj screen_timeout seconds 120)")"; post=$(sget system screen_off_timeout)
  if [ "$post" = 120000 ] && [[ $(acts) == screen_timeout:true* ]]; then result x_screen_timeout PASS "screen_off_timeout $pre→$post | $(acts)" "$(brief_trc)"
  else result x_screen_timeout FAIL "screen_off_timeout $pre→$post (want 120000) | $(acts)" "$(brief_trc)"; fi
  sput system screen_off_timeout 1800000
  # --- brightness (manual 50% → mode 0 + 128 = 1+round(254*0.5); then automatic → mode 1)
  pre="mode=$(sget system screen_brightness_mode) b=$(sget system screen_brightness)"
  act1 x_bright "$(arr "$(obj brightness level 50 auto false)")"; m1="mode=$(sget system screen_brightness_mode) b=$(sget system screen_brightness)"; a=$(acts)
  act1 x_bright_auto "$(arr "$(obj brightness auto true)")"; m2="mode=$(sget system screen_brightness_mode)"; b=$(acts)
  if [ "$m1" = "mode=0 b=128" ] && [ "$m2" = "mode=1" ] && [[ $a == brightness:true* && $b == brightness:true* ]]; then
    result x_brightness PASS "before $pre | 50%,manual → $m1 | auto → $m2" "$a / $b"
  else result x_brightness FAIL "before $pre | 50%,manual → $m1 (want mode=0 b=128) | auto → $m2 (want mode=1)" "$a / $b; $(brief_trc)"; fi
  sput system screen_brightness_mode 0
  # --- adb_wifi_set off/on (keeper off first, as the action's description says)
  if [ "$HAS_WIFI" = 1 ]; then
    rnb x_adbw; ensure_adbwifi_on >/dev/null
    local mk; mk=$(mark); bc KEEPER_OFF; wait_evt "$mk" KEEPER_OFF 10000
    act1 x_awoff "$(arr "$(obj adb_wifi_set state off)")"; a=$(acts)
    wait_setting global adb_wifi_enabled 0 5000; m1="$WAIT_VAL after ${WAIT_MS}ms"; sleep 5; local hold; hold=$(sget global adb_wifi_enabled)
    act1 x_awon "$(arr "$(obj adb_wifi_set state on)")" 40000; b=$(acts)
    wait_setting global adb_wifi_enabled 1 15000; m2="$WAIT_VAL after ${WAIT_MS}ms"
    mk=$(mark); bc KEEPER_ON; wait_evt "$mk" KEEPER_ON 10000
    if [[ $m1 == 0* && $hold == 0 && $m2 == 1* && $a == adb_wifi_set:true* && $b == adb_wifi_set:true* ]]; then
      result x_adb_wifi_set PASS "off → adb_wifi_enabled=$m1, still $hold 5 s later (keeper off) | on → $m2" "$a / $b"
    else result x_adb_wifi_set FAIL "off → $m1, 5 s later $hold | on → $m2" "$a / $b; $(brief_trc)"; fi
    ensure_adbwifi_on >/dev/null
  else result x_adb_wifi_set SKIP "" "no Wi-Fi on this image"; fi
  sec_m_actions_adb
  sec_m_actions_ui
  sec_m_actions_misc
  x_usb_check   # last: it briefly writes development_settings_enabled=0
}
x_usb_check() {
  local pre post
  # --- usb_debugging (development_settings_enabled 0 → 1; adb_enabled stays/becomes 1)
  sput global development_settings_enabled 0; pre="dev=$(sget global development_settings_enabled) adb=$(sget global adb_enabled)"
  act1 x_usb "$(arr "$(obj usb_debugging)")"; post="dev=$(sget global development_settings_enabled) adb=$(sget global adb_enabled)"
  if [ "$post" = "dev=1 adb=1" ] && [[ $(acts) == usb_debugging:true* ]]; then result x_usb_debugging PASS "$pre → $post" "$(acts)"
  else result x_usb_debugging FAIL "$pre → $post (want dev=1 adb=1)" "$(acts); $(brief_trc)"; fi
  sput global development_settings_enabled 1
}

# ---- ADB-link toggles: wifi_set, mobile_data_set, airplane_set, bluetooth_set
sec_m_actions_adb() {
  local a b m1 m2 ip pre
  rnb adb_toggles
  if [ "$PAIRED" != 1 ]; then
    act1 x_wifi_set "$(arr "$(obj wifi_set state off)")"; adb_needed_skip x_wifi_set "svc wifi"
    act1 x_mdata "$(arr "$(obj mobile_data_set state off)")"; adb_needed_skip x_mobile_data_set "svc data"
    act1 x_air "$(arr "$(obj airplane_set state on)")"; adb_needed_skip x_airplane_set "cmd connectivity airplane-mode"
    act1 x_bt "$(arr "$(obj bluetooth_set state on)")"; adb_needed_skip x_bluetooth_set "cmd bluetooth_manager"
    return 0
  fi
  if [ "$HAS_WIFI" = 1 ]; then
    ensure_adbwifi_on >/dev/null
    act1 x_wfoff "$(arr "$(obj wifi_set state off)")" 40000; a=$(acts)
    local t0; t0=$(now); while :; do ip=$(ipv4); [ -z "$ip" ] && break; (( $(now) - t0 > 15000 )) && break; sleep 0.3; done
    m1="wifi_on=$(sget global wifi_on) wlan0=${ip:-none} ($(( $(now) - t0 ))ms) adb_wifi_enabled=$(sget global adb_wifi_enabled)"
    act1 x_wfon "$(arr "$(obj wifi_set state on)")" 40000; b=$(acts); local bm; bm=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=wifi_set' | brief)
    t0=$(now); while :; do ip=$(ipv4); [ -n "$ip" ] && break; (( $(now) - t0 > 40000 )) && break; sleep 0.3; done
    m2="wifi_on=$(sget global wifi_on) wlan0=${ip:-none} ($(( $(now) - t0 ))ms)"
    wait_setting global adb_wifi_enabled 1 60000; local kb="keeper restored adb_wifi_enabled=$WAIT_VAL in ${WAIT_MS}ms"
    if [[ $a == wifi_set:true* && $b == wifi_set:true* && $m1 == "wifi_on=0 wlan0=none"* && $m2 == "wifi_on=1 wlan0=10."* ]]; then
      result x_wifi_set PASS "off → $m1 | on → $m2" "$a / $b; the 'on' step ran with Wireless debugging OFF, i.e. over the localhost:5555 fallback ($bm); $kb"
    else result x_wifi_set FAIL "off → $m1 | on → $m2" "$a / $b ($bm); $kb"; fi
    ensure_adbwifi_on >/dev/null
  else result x_wifi_set SKIP "" "no Wi-Fi on this image"; fi
  pre=$(sget global mobile_data)
  act1 x_mdoff "$(arr "$(obj mobile_data_set state off)")"; a=$(acts); wait_setting global mobile_data 0 8000; m1=$WAIT_VAL
  act1 x_mdon "$(arr "$(obj mobile_data_set state on)")"; b=$(acts); wait_setting global mobile_data 1 8000; m2=$WAIT_VAL
  if [ "$m1" = 0 ] && [ "$m2" = 1 ] && [[ $a == mobile_data_set:true* && $b == mobile_data_set:true* ]]; then result x_mobile_data_set PASS "global mobile_data $pre → off:$m1 → on:$m2" "$a / $b"
  else result x_mobile_data_set FAIL "global mobile_data $pre → off:$m1 → on:$m2" "$a / $b; $(brief_trc)"; fi
  act1 x_airon "$(arr "$(obj airplane_set state on)")" 40000; a=$(acts); wait_setting global airplane_mode_on 1 10000; m1=$WAIT_VAL
  act1 x_airoff "$(arr "$(obj airplane_set state off)")" 40000; b=$(acts); wait_setting global airplane_mode_on 0 10000; m2=$WAIT_VAL
  local t1; t1=$(now); while :; do ip=$(ipv4); [ -n "$ip" ] && break; (( $(now) - t1 > 45000 )) && break; sleep 0.3; done
  wait_setting global adb_wifi_enabled 1 60000; local kb2="after: wlan0=${ip:-none}, adb_wifi_enabled=$WAIT_VAL (${WAIT_MS}ms)"
  if [ "$m1" = 1 ] && [ "$m2" = 0 ] && [[ $a == airplane_set:true* && $b == airplane_set:true* ]]; then result x_airplane_set PASS "airplane_mode_on on:$m1 → off:$m2" "$a / $b; $kb2"
  else result x_airplane_set FAIL "airplane_mode_on on:$m1 → off:$m2" "$a / $b; $kb2; $(brief_trc)"; fi
  [ -z "$ip" ] && sh_ svc wifi enable >/dev/null
  ensure_adbwifi_on >/dev/null
  local feat; feat=$(sh_ pm list features | grep -c 'android.hardware.bluetooth$'); pre=$(sget global bluetooth_on)
  act1 x_bton "$(arr "$(obj bluetooth_set state on)")" 40000; a=$(acts); wait_setting global bluetooth_on 1 15000; m1=$WAIT_VAL
  act1 x_btoff "$(arr "$(obj bluetooth_set state off)")" 40000; b=$(acts); wait_setting global bluetooth_on 0 15000; m2=$WAIT_VAL
  if [ "$feat" = 0 ]; then result x_bluetooth_set SKIP "feature android.hardware.bluetooth absent | app: $a / $b | bluetooth_on $pre→$m1→$m2" "no Bluetooth hardware on this image"
  elif [ "$m1" = 1 ] && [ "$m2" = 0 ] && [[ $a == bluetooth_set:true* && $b == bluetooth_set:true* ]]; then result x_bluetooth_set PASS "bluetooth_on $pre → on:$m1 → off:$m2" "$a / $b"
  else result x_bluetooth_set FAIL "bluetooth_on $pre → on:$m1 → off:$m2" "$a / $b; $(brief_trc)"; fi
  [ "$pre" = 1 ] && sh_ cmd bluetooth_manager enable >/dev/null
}

# ---- screen input actions: key_event, tap, type_text, swipe, plus shell / force_stop
sec_m_actions_ui() {
  local a xy f0 f1 x y
  if [ "$PAIRED" != 1 ]; then
    act1 x_key "$(arr "$(obj key_event key HOME)")"; adb_needed_skip x_key_event "input keyevent"
    act1 x_tap "$(arr "$(obj tap x 10 y 10)")"; adb_needed_skip x_tap "input tap"
    act1 x_type "$(arr "$(obj type_text text ciTyped42)")"; adb_needed_skip x_type_text "input text"
    act1 x_swipe "$(arr "$(obj swipe x1 360 y1 900 x2 360 y2 300 ms 300)")"; adb_needed_skip x_swipe "input swipe"
    act1 x_shell "$(arr "$(obj shell command 'getprop ro.build.version.sdk' save_to ci_sdk)" "$(L 'sdk=${ci_sdk}')")"; adb_needed_skip x_shell "adb shell"
    result x_shell_var_quoting SKIP "" "needs the shell action (self-ADB link); sdk $SDK has no in-app pairing (EKM_UNAVAILABLE, see g1)"
    act1 x_fstop "$(arr "$(obj force_stop package com.android.settings)")"; adb_needed_skip x_force_stop "am force-stop"
    return 0
  fi
  # key_event HOME while Settings is in front
  sh_ am start -a android.settings.SETTINGS >/dev/null; wait_focus 'com.android.settings' 8000; f0=$FOCUS
  act1 x_key "$(arr "$(obj key_event key HOME)")"; a=$(acts)
  if wait_focus 'launcher|Launcher' 5000 && [[ $a == key_event:true* ]]; then result x_key_event PASS "focus before: $f0 → after: $FOCUS (${FOCUS_MS}ms after run)" "$a"
  else result x_key_event FAIL "focus before: $f0 → after: $FOCUS" "$a; $(brief_trc)"; fi
  # tap: in Fastmoor (Macros tab), tap the 'Log tab' nav item by coordinates → the Log page ('Copy all events') shows
  if open_fastmoor_tab Macros && xy=$(ui_find '^Log tab$' --exact --clickable); then
    read -r x y <<< "$xy"
    act1 x_tap "$(arr "$(obj tap x "$x" y "$y")")"; a=$(acts); sleep 1
    ui_dump after-x_tap
    if ui_has '^Copy all events$' --exact && [[ $a == tap:true* ]]; then result x_tap PASS "tap $x,$y → Log page visible ('Copy all events' found)" "$a"
    else result x_tap FAIL "tap $x,$y → Log page not detected" "$a; $(brief_trc)"; fi
  else result x_tap FAIL "harness could not open Fastmoor's Macros tab / find 'Log tab'" "ui: $(basename "$UI_XML")"; fi
  # type_text: Fastmoor › Macros › Import macros dialog, focus the field, type
  if open_fastmoor_tab Macros && xy=$(ui_find_scroll imp '^Import macros$' --exact --clickable); then
    tap $xy; sleep 1.2; ui_dump import-dialog
    if xy=$(python3 "$HERE/ui.py" findclass "$UI_XML" 'EditText'); then
      tap $xy; sleep 0.8
      act1 x_type "$(arr "$(obj type_text text ciTyped42)")"; a=$(acts); sleep 1
      ui_dump after-x_type; shot x-type-text
      if ui_has 'ciTyped42' && [[ $a == type_text:true* ]]; then result x_type_text PASS "typed 'ciTyped42' into the Import dialog field (found in UI dump)" "$a; shots/x-type-text.png"
      else result x_type_text FAIL "'ciTyped42' not in the field" "$a; $(brief_trc)"; fi
      if xy=$(ui_find '^cancel$' --exact --clickable); then tap $xy; else key BACK; key BACK; fi
    else result x_type_text FAIL "Import dialog EditText not found" "ui: $(basename "$UI_XML")"; key BACK; fi
  else result x_type_text FAIL "harness could not open the Import macros dialog" "ui: $(basename "$UI_XML")"; fi
  # swipe: scroll Settings' main list
  sh_ am start -a android.settings.SETTINGS >/dev/null; wait_focus 'com.android.settings' 8000; sleep 1
  ui_dump swipe-before; f0=$(python3 "$HERE/ui.py" texts "$UI_XML" | md5sum | cut -c1-8); local first0; first0=$(python3 "$HERE/ui.py" texts "$UI_XML" | sed -n 4p | cut -c1-80)
  act1 x_swipe "$(arr "$(obj swipe x1 $((SW / 2)) y1 $((SH * 3 / 4)) x2 $((SW / 2)) y2 $((SH / 4)) ms 300)")"; a=$(acts); sleep 1
  ui_dump swipe-after; f1=$(python3 "$HERE/ui.py" texts "$UI_XML" | md5sum | cut -c1-8); local first1; first1=$(python3 "$HERE/ui.py" texts "$UI_XML" | sed -n 4p | cut -c1-80)
  if [ "$f0" != "$f1" ] && [[ $a == swipe:true* ]]; then result x_swipe PASS "Settings list scrolled: UI hash $f0→$f1 (row 4 before: '$first0' after: '$first1')" "$a"
  else result x_swipe FAIL "UI hash $f0→$f1 (unchanged = no scroll)" "$a; $(brief_trc)"; fi
  key HOME
  # shell + save_to + ${var} in a later step
  act1 x_shell "$(arr "$(obj shell command 'getprop ro.build.version.sdk' save_to ci_sdk)" "$(L 'sdk=${ci_sdk}')")"
  if [[ $(logs_) == *"sdk=$SDK;"* || $(logs_) == "sdk=$SDK" ]] && [[ $(acts) == shell:true* ]]; then result x_shell PASS "LOG text=sdk=$SDK (shell output saved to ci_sdk, expanded via \${ci_sdk}) | $(lat)" "$(acts)"
  else result x_shell FAIL "logs=$(logs_) (want sdk=$SDK)" "$(acts); $(brief_trc)"; fi
  # shell ${var} quoting (vc2: values are inserted as one single-quoted word → no command injection via variables)
  act1 x_shellq "$(arr "$(obj set_var name ci_q op set value 'a b;echo INJ')" "$(obj shell command 'echo ${ci_q}' save_to ci_qo)" "$(L 'q=${ci_qo}')")"
  local ql; ql=$(evt_since "$RUN_MK" | grep -m1 -E 'EVT ACTION type=shell' | brief)
  if [[ $(logs_) == "q=a_b;echo_INJ;"* || $(logs_) == "q=a_b;echo_INJ" ]]; then result x_shell_var_quoting PASS "ci_q='a b;echo INJ' → shell 'echo \${ci_q}' output 'a b;echo INJ' (one word, ';' not executed) | LOG $(logs_)" "$ql"
  else result x_shell_var_quoting FAIL "logs=$(logs_) (want q=a_b;echo_INJ — anything else means the variable was split / ';' executed)" "$ql; $(acts); $(brief_trc)"; fi
  # force_stop Settings (+ refusal for Fastmoor itself)
  sh_ am start -a android.settings.SETTINGS >/dev/null; sleep 2; key HOME; sleep 0.5
  local p0 p1; p0=$(sh_ pidof com.android.settings | tr -d '\n')
  act1 x_fstop "$(arr "$(obj force_stop package com.android.settings)" "$(obj force_stop package "$PKG")")"; a=$(acts)
  sleep 1; p1=$(sh_ pidof com.android.settings | tr -d '\n')
  local selfmsg; selfmsg=$(evt_since "$RUN_MK" | grep 'EVT ACTION type=force_stop' | sed -n 2p | brief)
  if [ -n "$p0" ] && [ -z "$p1" ] && [[ $a == force_stop:true,force_stop:false* ]]; then result x_force_stop PASS "pidof com.android.settings before=$p0 after=${p1:-none}" "$a; own package refused: $selfmsg"
  else result x_force_stop FAIL "pidof before=${p0:-none} after=${p1:-none}" "$a; self: $selfmsg; $(brief_trc)"; fi
}

# ---- launch_app / open_url / send_intent / notify / toast / vibrate / volume / ringer / dnd / flashlight / http / logic
sec_m_actions_misc() {
  local a msg note f id v0 v1 m1 m2 m3
  local route_want="opened via adb"; [ "$PAIRED" != 1 ] && route_want="posted Tap to open"
  # launch_app from the background
  key HOME; sleep 1
  act1 x_launch "$(arr "$(obj launch_app package com.android.settings)")" 40000; a=$(acts)
  msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=launch_app' | brief)
  if [ "$PAIRED" = 1 ]; then
    if wait_focus 'com.android.settings' 6000 && [[ $msg == *"opened_via_adb"* || $msg == *"opened via adb"* ]]; then result x_launch_app PASS "$msg | focus → $FOCUS (${FOCUS_MS}ms)" "Fastmoor in background (FGS only) → monkey over self-ADB"
    else result x_launch_app FAIL "$msg | focus=$FOCUS" "expected 'opened via adb' + Settings in front; $(brief_trc)"; fi
  else
    f=$(sh_ dumpsys notification --noredact | grep -c 'Tap to open Settings')
    if [[ $msg == *"Tap_to_open"* || $msg == *"Tap to open"* ]] && [ "$f" -ge 1 ]; then result x_launch_app PASS "$msg | 'Tap to open Settings' notification records=$f" "unpaired sdk $SDK: background start blocked → documented Tap-to-open fallback"
    else result x_launch_app FAIL "$msg | Tap-to-open notification records=$f" "$(brief_trc)"; fi
  fi
  key HOME; sleep 1
  # open_url: first URL that resolves to an activity on this image
  local url="" cand q
  for cand in "http://10.0.2.2:$HTTP_PORT/ci.txt" "tel:5551234" "geo:51.5,-0.1"; do
    q=$(sh_ cmd package query-activities -a android.intent.action.VIEW -d "$cand" | grep -m1 -oE 'packageName=[^ ]+')
    if [ -n "$q" ]; then url=$cand; note="VIEW $cand resolves to ${q#packageName=}"; break; fi
  done
  if [ -z "$url" ]; then url="http://10.0.2.2:$HTTP_PORT/ci.txt"; note="no VIEW handler for http/tel/geo on this image"; fi
  local f0; f0=$(focus)
  act1 x_url "$(arr "$(obj open_url url "$url")")" 40000; a=$(acts)
  msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=open_url' | brief); sleep 2; f=$(focus)
  if [ "$PAIRED" = 1 ]; then
    if [[ $note == "no VIEW"* ]]; then result x_open_url SKIP "$msg | focus=$f" "$note — nothing can open a URL here"
    elif [[ $msg == *"opened"* ]] && [ "$f" != "$f0" ] && ! printf '%s' "$f" | grep -qiE 'launcher'; then result x_open_url PASS "$msg | focus $f0 → $f" "$note"
    else result x_open_url FAIL "$msg | focus $f0 → $f" "$note; $(brief_trc)"; fi
  else
    v0=$(sh_ dumpsys notification --noredact | grep -c 'Tap to open')
    if [[ $msg == *"posted_Tap_to_open"* || $msg == *"posted Tap to open"* ]]; then result x_open_url PASS "$msg | Tap-to-open records=$v0" "unpaired: documented fallback; $note"
    else result x_open_url FAIL "$msg" "$note; $(brief_trc)"; fi
  fi
  key HOME; sleep 1
  # send_intent → activity (Settings) from the background
  act1 x_intent_act "$(arr "$(obj send_intent target activity action android.settings.SETTINGS)")" 40000; a=$(acts)
  msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=send_intent' | brief)
  if [ "$PAIRED" = 1 ]; then
    if wait_focus 'com.android.settings' 6000 && [[ $msg == *"opened"* ]]; then result x_send_intent_activity PASS "$msg | focus → $FOCUS" "am start over self-ADB"
    else result x_send_intent_activity FAIL "$msg | focus=$FOCUS" "$(brief_trc)"; fi
  else
    if [[ $msg == *"Tap_to_open"* || $msg == *"Tap to open"* ]]; then result x_send_intent_activity PASS "$msg" "unpaired: documented Tap-to-open fallback"
    else result x_send_intent_activity FAIL "$msg" "$(brief_trc)"; fi
  fi
  key HOME; sleep 0.5
  # send_intent → broadcast to Fastmoor's own RUN action (receiver requires WRITE_SECURE_SETTINGS; Fastmoor holds it)
  imp ci_bc_target "$(TA ci_bc_target)" '[]' "$(arr "$(L end_ci_bc_target)")" || true
  act1 x_intent_bc "$(arr "$(obj send_intent target broadcast action com.lulabs.fastmoor.action.RUN package com.lulabs.fastmoor extras 'name=ci_bc_target')")"
  a=$(acts); local tmk=$RUN_MK
  if wait_end "$tmk" ci_bc_target 15000; then
    local tl; tl=$(evt_since "$tmk" | grep -m1 'EVT MACRO_RUN name=ci_bc_target' | brief)
    result x_send_intent_broadcast PASS "$a | target ran: $tl" "broadcast with extra name=ci_bc_target reached AutomationReceiver (permission WRITE_SECURE_SETTINGS held by Fastmoor)"
  else result x_send_intent_broadcast FAIL "$a | ci_bc_target did not run" "$(evt_brief "$tmk" ': EVT (ACTION|AGENT_RUN|MACRO)' | cut -c1-500)"; fi
  del_macro ci_bc_target
  # notify
  act1 x_notify "$(arr "$(obj notify title CI_notify_42 text 'hello from ci')")"; a=$(acts)
  id=$(java_hash_mod "x_notify|CI_notify_42" 3000 1000)
  local nd nrec ntit; nd=$(sh_ dumpsys notification --noredact)
  nrec=$(printf '%s\n' "$nd" | grep -m1 -E "pkg=$PKG .*id=$id " | grep -oE "id=$id .*channel=[a-z_]+" | cut -c1-160)
  ntit=$(printf '%s\n' "$nd" | grep -m1 -oE "android\.title=[A-Za-z]+ \(CI_notify_42\)")
  if [[ $a == notify:true* ]] && [ -n "$nrec" ] && [ -n "$ntit" ]; then result x_notify PASS "record: $nrec | $ntit" "notification id=$id = 3000+floorMod(hash(macroId|title),1000)"
  else result x_notify FAIL "$a | expected id=$id title CI_notify_42 | record: ${nrec:-none} | title: ${ntit:-none}" "$(brief_trc)"; fi
  # toast (best effort: NotificationManagerService toast queue / SystemUI toast window)
  act1 x_toast "$(arr "$(obj toast text CI_toast_42)")"; a=$(acts)
  local tseen="" t0; t0=$(now)
  while (( $(now) - t0 < 3500 )); do
    tseen=$(sh_ dumpsys notification | grep -iE 'toast' | grep -m1 "$PKG")
    [ -z "$tseen" ] && tseen=$(sh_ dumpsys window windows | grep -iE 'Window\{.*Toast' | head -1)
    [ -n "$tseen" ] && break; sleep 0.2
  done
  if [[ $a == toast:true* ]] && [ -n "$tseen" ]; then result x_toast PASS "$a | seen $(( $(now) - t0 ))ms after run: $(clean "$tseen" | cut -c1-160)" ""
  elif [[ $a == toast:true* ]]; then result x_toast SKIP "$a | no toast record/window observed within 3.5 s" "the app reports the toast posted, but this image exposes no toast record in dumpsys notification/window — not measurable"
  else result x_toast FAIL "$a" "$(brief_trc)"; fi
  # vibrate
  act1 x_vib "$(arr "$(obj vibrate ms 200)")"; a=$(acts); msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=vibrate' | brief)
  if [ "$SDK" -ge 31 ]; then v1=$(sh_ dumpsys vibrator_manager | grep -m1 -E "$PKG|uid=.*opPkg=$PKG"); else v1=$(sh_ dumpsys vibrator | grep -m1 "$PKG"); fi
  if [[ $msg == *"no_vibrator"* || $msg == *"no vibrator"* ]]; then result x_vibrate SKIP "$msg" "emulator reports no vibrator"
  elif [[ $a == vibrate:true* ]] && [ -n "$v1" ]; then result x_vibrate PASS "$msg | vibrator dump: $(clean "$v1" | cut -c1-200)" ""
  elif [[ $a == vibrate:true* ]]; then result x_vibrate SKIP "$msg | no vibration record for $PKG in dumpsys" "app ok=true but the emulator's vibrator dump shows no record — not measurable"
  else result x_vibrate FAIL "$msg" "$(brief_trc)"; fi
  # volume (media 40%)
  v0=$(music_vol)
  act1 x_vol "$(arr "$(obj volume stream media level 40)")"; a=$(acts); msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=volume' | brief)
  v1=$(music_vol)
  local want; want=$(printf '%s' "$msg" | grep -oE 'media_[0-9]+' | tr -dc 0-9)
  if [[ $a == volume:true* ]] && [ -n "$want" ] && [[ $v1 == "volume is $want in range"* ]]; then result x_volume PASS "$msg | device: before '$v0' → after '$v1'" "media 40% = scale(40,max,min)"
  else result x_volume FAIL "$msg | device: '$v0' → '$v1' (want index $want)" "$(brief_trc)"; fi
  # ringer_mode (vibrate / silent / normal); silent needs notification-policy access
  local dndroute
  if [ "$PAIRED" = 1 ]; then sh_ cmd notification disallow_dnd "$PKG" >/dev/null; dndroute="access revoked first (cmd notification disallow_dnd) so the app's self-grant over self-ADB is exercised"
  else sh_ cmd notification allow_dnd "$PKG" >/dev/null; dndroute="unpaired: harness granted access (cmd notification allow_dnd) like the user would in Settings"; fi
  act1 x_ring_vib "$(arr "$(obj ringer_mode mode vibrate)")"; m1="vibrate→$(ringer_state) [$(acts)]"
  act1 x_ring_sil "$(arr "$(obj ringer_mode mode silent)")" 40000; m2="silent→$(ringer_state) [$(acts)]"
  local sg; sg=$(evt_since "$RUN_MK" | grep -m1 'EVT DND_ACCESS_SELF_GRANTED' | brief)
  act1 x_ring_nor "$(arr "$(obj ringer_mode mode normal)")"; m3="normal→$(ringer_state) [$(acts)]"
  if [[ $m1 == "vibrate→external=VIBRATE "* && $m2 == "silent→external=SILENT "* && $m3 == "normal→external=NORMAL "* ]]; then result x_ringer_mode PASS "$m1 | $m2 | $m3" "external = AudioManager.getRingerMode() (what the user sees); internal/mode_ringer stays VIBRATE for app-set silent since Android 9 (silent is implemented via zen); $dndroute; ${sg:-no DND_ACCESS_SELF_GRANTED line}"
  else result x_ringer_mode FAIL "$m1 | $m2 | $m3 (want external VIBRATE/SILENT/NORMAL)" "$dndroute; ${sg:-no self-grant line}; $(brief_trc)"; fi
  # dnd
  act1 x_dnd_pri "$(arr "$(obj dnd mode priority)")" 40000; m1="priority→zen_mode=$(sget global zen_mode) [$(acts)]"
  act1 x_dnd_off "$(arr "$(obj dnd mode off)")" 40000; m2="off→zen_mode=$(sget global zen_mode) [$(acts)]"
  if [[ $m1 == "priority→zen_mode=1 "* && $m2 == "off→zen_mode=0 "* ]]; then result x_dnd PASS "$m1 | $m2" "notification-policy access: $dndroute"
  else result x_dnd FAIL "$m1 | $m2 (want 1/0)" "$(brief_trc)"; fi
  # flashlight
  act1 x_torch "$(arr "$(obj flashlight state on)")"; a=$(acts); msg=$(evt_since "$RUN_MK" | grep -m1 'EVT ACTION type=flashlight' | brief)
  local cams; cams=$(sh_ dumpsys media.camera | grep -m1 -oE 'Number of camera devices: [0-9]+')
  if [[ $a == flashlight:false* ]]; then result x_flashlight SKIP "$msg | $cams" "emulator has no torch-capable camera; the app's refusal above is the measured behaviour"
  else
    local tor; tor=$(sh_ dumpsys media.camera | grep -m1 -iE 'torch.*(on|enabled)')
    if [ -n "$tor" ]; then result x_flashlight PASS "$msg | $tor" ""; else result x_flashlight FAIL "$msg | torch state not on: $cams" ""; fi
    act1 x_torch_off "$(arr "$(obj flashlight state off)")"
  fi
  # http: LAN (cleartext, runner via 10.0.2.2), WAN (https), 404
  act1 x_http "$(arr "$(obj http method GET url "http://10.0.2.2:$HTTP_PORT/ci.txt" save_to ci_body)" "$(L 'lan=${http_code}_${ci_body}')" \
    "$(obj http method GET url https://www.gstatic.com/generate_204)" "$(L 'wan=${http_code}')" \
    "$(obj http method GET url "http://10.0.2.2:$HTTP_PORT/missing")" "$(L 'miss=${http_code}')")" 60000
  local hl; hl=$(evt_since "$RUN_MK" | grep 'EVT ACTION type=http' | brief | paste -sd'|' | sed 's/|/ | /g')
  local srv; srv=$(grep -cE '"GET /(ci.txt|missing)' "$OUT/dumps/http-server.log" 2>/dev/null)
  local L1; L1=$(logs_)
  if [[ $L1 == *"lan=200_fastmoor-http-ok"* ]]; then result x_http_lan PASS "LOG $L1 | runner server saw $srv request(s)" "$hl"
  else result x_http_lan FAIL "LOG $L1 (want lan=200_fastmoor-http-ok) | runner server saw ${srv:-0} request(s)" "$hl"; fi
  if [[ $L1 == *"wan=204"* ]]; then result x_http_wan PASS "LOG $L1" "https://www.gstatic.com/generate_204 → http_code 204 (ok=true for 2xx)"
  else result x_http_wan FAIL "LOG $L1 (want wan=204)" "$hl"; fi
  # wait 3 s (device-clock gap between the two log steps)
  act1 x_wait "$(arr "$(L w_start)" "$(obj wait seconds 3)" "$(L w_end)")" 20000
  since "$RUN_MK" > "$OUT/dumps/.w.tmp"; local wg; wg=$(python3 "$HERE/summarize.py" gaps "$OUT/dumps/.w.tmp" 'Fastmoor: EVT LOG text=w_(start|end)( |$)')
  local gap; gap=$(field "$wg" gaps_ms)
  if [[ $gap =~ ^[0-9]+$ ]] && (( gap >= 2950 && gap <= 4000 )); then result x_wait PASS "w_start→w_end ${gap}ms for wait seconds=3" "$(acts)"
  else result x_wait FAIL "w_start→w_end ${gap}ms" "$(acts); $wg"; fi
  # if / else
  local IFC='{"type":"variable","params":{"name":"ci_if","op":"eq","value":"yes"},"negate":false}'
  local IF1="{\"type\":\"if\",\"params\":{},\"conds\":[$IFC],\"condMode\":\"all\",\"then\":[$(L then_yes)],\"otherwise\":[$(L else_yes)]}"
  local IF2="{\"type\":\"if\",\"params\":{},\"conds\":[$IFC],\"condMode\":\"all\",\"then\":[$(L then_no)],\"otherwise\":[$(L else_no)]}"
  act1 x_if "$(arr "$(obj set_var name ci_if op set value yes)" "$IF1" "$(obj set_var name ci_if op set value no)" "$IF2")"
  local il; il=$(evt_since "$RUN_MK" | grep 'EVT ACTION type=if' | brief | paste -sd'|')
  if [ "$(logs_)" = "then_yes;else_no;end_x_if" ]; then result x_if_else PASS "logs=$(logs_) | $il" "ci_if=yes → then branch; ci_if=no → else branch"
  else result x_if_else FAIL "logs=$(logs_) (want then_yes;else_no;end_x_if) | $il" "$(brief_trc)"; fi
  # set_var set/add/append
  act1 x_setvar "$(arr "$(obj set_var name ci_n op set value 5)" "$(obj set_var name ci_n op add value 3)" "$(obj set_var name ci_s op set value ab)" "$(obj set_var name ci_s op append value x)" "$(L 'n=${ci_n}_s=${ci_s}')")"
  if [[ $(logs_) == "n=8_s=abx;"* ]]; then result x_set_var PASS "LOG $(logs_) (5 add 3 = 8; ab append x = abx)" "$(acts)"
  else result x_set_var FAIL "logs=$(logs_) (want n=8_s=abx)" "$(brief_trc)"; fi
  # run_macro
  imp x_child '[]' '[]' "$(arr "$(L child_ran)")" || true
  act1 x_runm "$(arr "$(obj run_macro macro x_child)")"
  if [ "$(logs_)" = "child_ran;end_x_runm" ] && [[ $(acts) == *"run_macro:true"* ]]; then result x_run_macro PASS "logs=$(logs_) | $(acts)" "child (no triggers) ran inline before the parent's next step"
  else result x_run_macro FAIL "logs=$(logs_) (want child_ran;end_x_runm) | $(acts)" "$(brief_trc)"; fi
  # stop (this macro): steps after stop must not run
  imp x_stop "$(TA x_stop)" '[]' "$(arr "$(L before_stop)" "$(obj stop)" "$(L after_stop)")" || true
  settle 0.3; local smk; smk=$(mark); stimb run_x_stop "am broadcast -f 32 -n $RCV -a $PKG.action.RUN --es name x_stop >/dev/null"
  wait_evt "$smk" ACTION 15000 "" 'type=stop'; sleep 2.5; trc "$smk" run_x_stop agent x_stop
  if [ "$(logs_)" = before_stop ] && [[ $(acts) == "log:true,stop:true" ]]; then result x_stop PASS "logs=$(logs_) actions=$(acts) (after_stop never logged within 2.5 s)" ""
  else result x_stop FAIL "logs=$(logs_) actions=$(acts)" "$(brief_trc)"; fi
  # stop another running macro
  imp ci_long "$(arr "$(obj setting_changed ns global key fastmoor_ci_long)")" '[]' "$(arr "$(L long_start)" "$(obj wait seconds 20)" "$(L long_end)")" || true
  imp x_stopper "$(TA x_stopper)" '[]' "$(arr "$(obj stop macro ci_long)" "$(L end_x_stopper)")" || true
  settle 0.5; local lmk; lmk=$(mark); stim start_ci_long "settings put global fastmoor_ci_long $RANDOM"
  wait_evt "$lmk" LOG 15000 "" 'text=long_start'
  run_agent x_stopper 15000
  local cl=""; wait_evt "$lmk" MACRO_CANCELLED 5000 "" 'name=ci_long' && cl=$WAIT_LINE
  sleep 3; local le; le=$(evt_since "$lmk" | grep -c 'EVT LOG text=long_end')
  local wl; wl=$(evt_since "$lmk" | grep -m1 'EVT ACTION type=wait' | brief)
  if [ -n "$cl" ] && [ "$le" = 0 ]; then result x_stop_other PASS "$cl | $wl | long_end lines=$le" "stopper actions: $(acts)"
  else result x_stop_other FAIL "cancelled: ${cl:-none} | $wl | long_end lines=$le" "$(acts); $(evt_brief "$lmk" ': EVT (ACTION|MACRO|LOG)' | cut -c1-500)"; fi
  # log action: proven by every end_<id> line above
  local nlog; nlog=$(grep -c 'EVT LOG text=end_' "$(seg_file $SEG)")
  if [ "$nlog" -ge 5 ]; then result x_log PASS "EVT LOG text=end_<id> lines this segment=$nlog" "every test macro ends with a log step"
  else result x_log FAIL "EVT LOG lines=$nlog" ""; fi
}

# ================================================================= (f3) does the localhost:5555 link survive Wi-Fi off?
sec_f3() {
  log "== (f3) 5555 link with Wi-Fi off"
  rnb f3
  local c=f3_5555_survives_wifi_off
  if [ "$PAIRED" != 1 ]; then result $c SKIP "" "needs self-ADB pairing; sdk $SDK has no TLS keying-material export (EKM_UNAVAILABLE in g1), so Fastmoor has no ADB link to test, with or without Wi-Fi"; return 0; fi
  if [ "$HAS_WIFI" != 1 ]; then result $c SKIP "" "no Wi-Fi on this image"; return 0; fi
  local l0 l1 t0 aw awms ip st sl ms aw2 rest fx tc0
  ensure_adbwifi_on >/dev/null
  status_line f3-before; local st0=$STATUS_LINE
  l0=$(listen5555); fx=$(field "$st0" fixed)
  t0=$(now); stim f3_woff "svc wifi disable"
  wait_setting global adb_wifi_enabled 0 20000 "$t0"; aw=$WAIT_VAL; awms=$WAIT_MS
  sleep 2; l1=$(listen5555); ip=$(ipv4)
  status_line f3-wifi-off; st=$STATUS_LINE
  local mk2; settle 0.5; mk2=$(mark); tc0=$(now); bcb SHELL_TEST --es cmd id
  sl=""; wait_evt "$mk2" 'SHELL_OK|SHELL_FAIL' 40000 "$tc0" && sl=$WAIT_LINE; ms=$WAIT_MS
  aw2=$(sget global adb_wifi_enabled)
  # restore Wi-Fi + Wireless debugging (keeper)
  stim f3_won "svc wifi enable"
  local t1; t1=$(now); while :; do [ -n "$(ipv4)" ] && break; (( $(now) - t1 > 45000 )) && break; sleep 0.3; done
  wait_setting global adb_wifi_enabled 1 60000; rest="after re-enable: wlan0 back in $(( $(now) - t1 ))ms total, keeper set adb_wifi_enabled=$WAIT_VAL"
  ensure_adbwifi_on >/dev/null
  local meas="Wi-Fi off → adb_wifi_enabled=$aw after ${awms}ms, wlan0=${ip:-none} | guest LISTEN :5555 before=$l0 during=$l1 | STATUS during: wifi=$(field "$st" wifi) adbwifi=$(field "$st" adbwifi) tls=$(field "$st" tls) fixed=$(field "$st" fixed) p5555=$(field "$st" p5555) | SHELL_TEST → ${sl:-no SHELL_OK/FAIL in 40 s} (${ms}ms) with adb_wifi_enabled=$aw2"
  local conf="CONFOUND: on this image the emulator's own adbd already listened on guest :5555 before FIXED_PORT_ON (listen5555_at_setup=$(grep -m1 listen5555_at_setup "$OUT/dumps/device.txt" | cut -d= -f2-); f1 saw PORT5555_OK state=already, no TCPIP_SENT). So this proves Fastmoor's fallback (Wireless debugging off → localhost:5555) works against an adbd listening on 5555; it does not prove that the listener created by \`adb tcpip 5555\` on a phone survives Wi-Fi off. fixed-port setting=$fx. $rest"
  if [ "$aw" != 0 ]; then result $c SKIP "$meas" "Android kept adb_wifi_enabled=$aw for 20 s after Wi-Fi off — premise (Wireless debugging off) not reached. $conf"
  elif [[ $sl == *"EVT SHELL_OK"* && $sl == *"uid=2000(shell)"* ]] && [ "$aw2" = 0 ]; then result $c PASS "SURVIVES: $meas" "$conf"
  else result $c FAIL "DOES NOT SURVIVE: $meas" "$conf; evts: $(evt_brief "$mk2" ': EVT (SHELL|TLS|PORT|ADB)' | cut -c1-400)"; fi
}

# ================================================================= UI after the engine run (+ dark mode on API 34)
ui_after() {
  log "== UI after engine run"
  local t xy lum light=() dark=() darkr=() ok=1
  sh_ am start -n "$PKG/.MainActivity" >/dev/null; sleep 1.5; ui_dump ui2-start
  for t in Macros Status Log Setup; do
    if tab_go "$t" "ui2-$t"; then sleep 0.8; lum=$(shot_luma "ui2-$t-light"); light+=("$t=${lum%% *}"); else light+=("$t=nan"); fi
  done
  ui_dump ui2-macros-list
  if [ "$API" != 34 ]; then result ui_dark SKIP "light luma: ${light[*]}" "dark-mode screenshots are taken on API 34 only (one API, by design); light screenshots shots/ui2-*-light.png"; key HOME; return 0; fi
  sh_ cmd uimode night yes >/dev/null; sleep 2.5
  local nm; nm=$(sh_ cmd uimode night | tr -d '\n')
  for t in Macros Status Log Setup; do
    if tab_go "$t" "ui2-$t-dark"; then sleep 0.8; lum=$(shot_luma "ui2-$t-dark-live"); dark+=("$t=${lum%% *}"); else dark+=("$t=nan"); fi
  done
  # relaunch (Back out of the activity, start it again) → onCreate under the night configuration
  key BACK; sleep 0.5; key BACK; sleep 0.8
  sh_ am start -n "$PKG/.MainActivity" >/dev/null; sleep 1.5
  for t in Macros Status Log Setup; do
    if tab_go "$t" "ui2-$t-dark2"; then sleep 0.8; lum=$(shot_luma "ui2-$t-dark"); darkr+=("$t=${lum%% *}"); else darkr+=("$t=nan"); fi
  done
  sh_ cmd uimode night no >/dev/null; sleep 1.5
  local i lv dv rv bad=()
  for i in 0 1 2 3; do
    lv=${light[$i]:-x=0}; lv=${lv#*=}; dv=${dark[$i]:-x=999}; dv=${dv#*=}; rv=${darkr[$i]:-x=999}; rv=${rv#*=}
    python3 -c "import sys; l,r=float(sys.argv[1]),float(sys.argv[2]); sys.exit(0 if l-r>=60 else 1)" "${lv:-0}" "${rv:-999}" 2>/dev/null || bad+=("tab$i(relaunch)")
    python3 -c "import sys; l,r=float(sys.argv[1]),float(sys.argv[2]); sys.exit(0 if l-r>=60 else 1)" "${lv:-0}" "${dv:-999}" 2>/dev/null || bad+=("tab$i(live)")
  done
  local meas="mean luma light: ${light[*]} | dark live switch: ${dark[*]} | dark after relaunch: ${darkr[*]} | $nm"
  if [ ${#bad[@]} -eq 0 ]; then result ui_dark PASS "$meas" "dark ≥60 luma darker on every tab, live and after relaunch; shots/ui2-*-dark.png, shots/ui2-*-dark-live.png"
  elif [[ "${bad[*]}" != *relaunch* ]]; then result ui_dark FAIL "$meas" "after relaunch dark is fine, but the live switch (activity keeps running: android:configChanges includes uiMode) did not re-theme: ${bad[*]} — APP BUG candidate"
  else result ui_dark FAIL "$meas" "not dark enough: ${bad[*]}"; fi
  key HOME
}

# ================================================================= probes that must survive into the reboot / update
eng_probes_import() {
  imp t_boot "$(arr "$(obj boot)")" '[]' "$(arr "$(L end_t_boot)")" || true; echo "t_boot import: $IMP_LINE" >> "$OUT/dumps/time-triggers.txt"
  imp t_upd "$(arr "$(obj app_updated)")" '[]' "$(arr "$(L end_t_upd)")" || true; echo "t_upd import: $IMP_LINE" >> "$OUT/dumps/time-triggers.txt"
}
eng_cleanup() {
  local id n=0
  for id in "${ENG_IDS[@]}"; do
    case $id in t_boot|t_upd) continue ;; esac
    timeout 20 adb shell am broadcast -f 32 -n "$RCV" -a "$PKG.action.DELETE_MACRO" --es id "$id" >/dev/null 2>&1; n=$((n + 1))
  done
  log "deleted $n CI macros (boot/app_updated probes kept)"
}
check_t_boot() { # <mark of the post-reboot segment> <host T0 at boot_completed>
  wait_end "$1" t_boot 120000 "$2"; local hms=$WAIT_MS
  trc "$1" - boot t_boot
  local bl; bl=$(evt_since "$1" | grep -m1 -E 'EVT BOOT action=(LOCKED_)?BOOT_COMPLETED' | brief)
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ]; then result t_boot PASS "boot_completed→end_t_boot ${hms}ms (host) | TRIGGER→MACRO_RUN=$(tf tr_t2r)ms" "${bl:-?} | $(brief_trc)"
  else result t_boot FAIL "trig=$(tf tr_trig) run=$(tf tr_run) after ${hms}ms" "${bl:-no BOOT} | $(evt_brief "$1" ': EVT (BOOT|TRIGGER|MACRO|APP_START)' | cut -c1-500)"; fi
}
sec_upd() {
  log "== app_updated (adb install -r of the same APK)"
  local mk t0 out ims bl p st
  settle 0.5; mk=$(mark); stim upd "true"; t0=$(now)
  out=$(timeout 240 adb install -r "$APK" 2>&1 | tr -d '\r' | tail -2 | paste -sd' '); ims=$(( $(now) - t0 ))
  wait_end "$mk" t_upd 60000 "$t0"; local ems=$WAIT_MS
  trc "$mk" upd app_updated t_upd
  bl=$(evt_since "$mk" | grep -m1 'EVT BOOT action=MY_PACKAGE_REPLACED' | brief)
  p=$(perm_state); status_line after-update; st=$STATUS_LINE
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [ -n "$bl" ] && [ "$p" = true ]; then
    result t_app_updated PASS "install -r ${ims}ms ($out) | install start→end_t_upd ${ems}ms | $bl | TRIGGER→MACRO_RUN=$(tf tr_t2r)ms" "WRITE_SECURE_SETTINGS after update=$p; STATUS keeper=$(field "$st" keeper) adbwifi=$(field "$st" adbwifi)"
  else result t_app_updated FAIL "install -r ${ims}ms ($out) | trig=$(tf tr_trig) run=$(tf tr_run) | ${bl:-no BOOT action=MY_PACKAGE_REPLACED}" "perm=$p; $(evt_brief "$mk" ': EVT (BOOT|TRIGGER|MACRO|APP_START)' | cut -c1-500)"; fi
  bc DELETE_MACRO --es id t_boot; bc DELETE_MACRO --es id t_upd
}

# ================================================================= what this emulator cannot exercise
nx() { result "nx_$1" SKIP "not exercisable on the emulator" "$2"; echo "nx_$1: $2" >> "$OUT/not-exercisable.txt"; }
nx_list() {
  : > "$OUT/not-exercisable.txt"
  nx bssid_approval "Per-network 'Always allow on this network' prompts on new BSSIDs (mesh / roaming between APs): the emulator has one virtual AP (AndroidWifi); the prompt chain was exercised once in (a) for that single BSSID."
  nx oem_ui "Samsung One UI / other OEM Settings layouts, Auto Blocker, OEM battery killers and their Developer-options paths: AOSP 'default' images only."
  nx tcpip_listener "Whether the adbd listener created by 'adb tcpip 5555' (FIXED_PORT_ON → TCPIP_SENT) survives Wi-Fi off/reboot on a phone: on API 34/35/36 the emulator's adbd already listens on :5555 from boot (no TCPIP_SENT), on API 30 there is no pairing."
  nx lan_tailscale "Reaching :5555 from another LAN host or over Tailscale: the runner reaches the guest only through 'adb forward' (f2)."
  nx doze "Doze / App Standby with the screen off and unplugged for hours (alarm deferral, FGS restrictions over time): jobs last minutes with the device charging; interval/time_of_day were measured awake."
  nx shortcut_pin "Pinning a launcher shortcut (requestPinShortcut confirmation sheet + launcher tap): a real pinned-shortcut tap carries the per-macro token, which lives in app-private storage, so CI only proves the tokenless refusal (t_shortcut_no_token_refused); manual runs are covered by the RUN broadcast (t_agent); the in-app Run button is not tapped by CI."
  nx secure_lock "Direct boot before first unlock with a PIN/pattern lock screen, and 'unlocked' after a real credential: emulator lock screen is swipe-only."
  nx ssid_match "SSID-specific Wi-Fi triggers/constraints (need location permission + location on): only the any-network variants were exercised."
  nx cellular "Real carrier data / cellular transport changes: mobile_data_set was verified on the emulator's simulated radio setting only."
  if [ "$(sh_ pm list features | grep -c 'android.hardware.bluetooth$')" = 0 ]; then nx bluetooth_hw "Bluetooth toggling: no Bluetooth hardware on this image."; fi
  nx torch "Flashlight: the emulator has no torch-capable camera."
  nx real_vibration "Physical vibration / toast visibility as a user sees them: only the app's ok flag and any dumpsys records were checked."
  if [ "$PAIRED" != 1 ]; then nx self_adb "Everything that needs Fastmoor's self-ADB link (in-app pairing, wifi/mobile/airplane/bluetooth toggles, tap/swipe/type/key, shell, force_stop, adb launch routes, f1–f3): sdk $SDK lacks TLS keying-material export (EKM_UNAVAILABLE)."; fi
  if [ "${P2:-0}" = 1 ]; then p2_nx; fi
}

# ================================================================= orchestration of the engine section
sec_m() {
  log "== (m) macro engine coverage (paired=$PAIRED)"
  eng_prep
  eng_time_import
  sec_m_constraints
  sec_m_triggers
  sec_m_actions
  eng_time_eval
  eng_probes_import
  status_line after-m
}
