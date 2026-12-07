# shellcheck shell=bash
# Fastmoor emulator CI — Phase-2 coverage (0.2.x, versionCode >= 10). Sourced by ci/run_e2e.sh after e2e_engine.sh and run
# right after sec_m (uses its helpers: imp/obj/arr/L/TA/act1/run_agent/stim/wait_end/trc/tf/lat/acts/logs_/del_macro).
# Hooks: lead's P2_TRIGGERS_NOTES + P2_ACTIONS_NOTES "CI HOOKS" and docs/AUTOMATION.md "Phase 2". Every row carries the
# measured EVT lines / HTTP codes / setting values; anything the emulator can't produce is SKIP with the reason.
P2=0; P2_VC=""
P2_HOOK_HOST_PORT=18765                          # host end of `adb forward` → guest 8765 (host 8765 = x_http server)
P2_TOKEN=cccccccccccccccccccccccccccccccc        # CI-only webhook token (32 × c), not a secret
P2_BAD_TOKEN=dddddddddddddddddddddddddddddddd
P2_GEO_FILE=""; P2_GEO_PID=""
GEO_LON=-0.1246; GEO_IN_LAT=51.5007; GEO_OUT_LAT=51.5107   # fence centre / ~1.1 km north (geo fix takes LONGITUDE first)
A11Y_SVC="$PKG/$PKG.FastmoorAccessibilityService"; A11Y_PREV=""; A11Y_PREV_ON=""; A11Y_SET=0

p2_detect() {
  P2_VC=$(sh_ dumpsys package "$PKG" | grep -m1 -oE 'versionCode=[0-9]+' | tr -dc 0-9)
  if [[ $P2_VC =~ ^[0-9]+$ ]] && (( P2_VC >= 10 )); then P2=1; fi
}
u_() { printf '%s' "$1" | tr '_' ' '; }                       # EVT values are logged with spaces turned into '_'
p2_evt() { evt_since "$1" | grep -E ": EVT ($2)( |\$)" | grep -E -- "${3:-.}" | brief | head -"${4:-3}" | paste -sd'|' | cut -c1-600; }
p2_count() { evt_since "$1" | grep -E ": EVT ($2)( |\$)" | grep -cE -- "${3:-.}"; }
p2_act() { evt_since "$1" | grep -E ": EVT ACTION type=$2( |\$)" | brief | head -"${3:-1}" | paste -sd'|' | cut -c1-400; }
p2_wake() { key KEYCODE_WAKEUP; sh_ wm dismiss-keyguard >/dev/null; }
p2_imp() { imp "$@" || log "p2: import of $1 failed: $IMP_LINE"; }
hcurl() { # <body-out> <curl args…> → HTTP code on stdout (000 = no HTTP response)
  local o=$1 c; shift
  c=$(timeout 20 curl -s -m 10 -H 'Expect:' -o "$o" -w '%{http_code}' "$@" 2>/dev/null); printf '%s' "${c:-000}"
}
notif_perm() { sh_ dumpsys package "$PKG" | grep -m1 -oE 'POST_NOTIFICATIONS: granted=[a-z]+' | sed 's/.*=//'; }

# ---------------------------------------------------------------- notification_received
p2_notif() {
  local mk0 mk mkn t0 conn tl neg nposted priv=ok retry=""
  mk0=$(mark); t0=$(now)
  sh_ cmd notification allow_listener "$PKG/$PKG.NotifListener" >> "$OUT/dumps/p2.txt"
  if wait_evt "$mk0" NOTIF_LISTENER 20000 "$t0" 'state=connected'; then conn="$WAIT_LINE (allow_listener→connected ${WAIT_MS}ms)"
  else conn="no NOTIF_LISTENER state=connected within 20 s"; fi
  p2_imp p2_notif "$(arr "$(obj notification_received app '' text fastmoorci ignore_ongoing true)")" '[]' \
    "$(arr "$(L 'nd=${trigger_app}|${trigger_title}|${trigger_text}')" "$(L end_p2_notif)")"
  settle 1; mk=$(mark); t0=$(now)
  stim notif "cmd notification post -t 'CI title' ci_tag_$RANDOM 'fastmoorci hello world' >/dev/null"   # no digits: Android 15+ may redact OTP-like text for listeners
  wait_end "$mk" p2_notif 20000 "$t0"; settle 0.3; trc "$mk" notif notification_received p2_notif
  if [ "$(tf tr_run)" != 1 ]; then   # miss: keep the listener state as evidence, then one retry with a new tag
    { echo "--- notification miss $(date -u +%T)"; sh_ dumpsys notification | grep -iE -A4 'notification listeners|NotifListener' | head -40; } >> "$OUT/dumps/p2.txt"
    retry="first post missed"; mk=$(mark); t0=$(now)
    stim notif_retry "cmd notification post -t 'CI title' ci_tag_$RANDOM 'fastmoorci again please' >/dev/null"
    wait_end "$mk" p2_notif 20000 "$t0"; settle 0.3; trc "$mk" notif_retry notification_received p2_notif
    retry+=", retry trig=$(tf tr_trig) run=$(tf tr_run)"
  fi
  tl=$(evt_since "$mk" | grep -m1 'EVT TRIGGER type=notification_received' | brief)
  [[ $tl == *fastmoorci* ]] && priv="TRIGGER line carries the notification text"
  settle 0.5; mkn=$(mark)
  stim notif_neg "cmd notification post -t 'CI other' ci_tag_$RANDOM 'unrelated words' >/dev/null"
  sleep 6; neg=$(p2_count "$mkn" MACRO_RUN 'name=p2_notif( |$)'); nposted=$(p2_count "$mk0" NOTIF_POSTED)
  # observation only (not part of the verdict): an OTP-looking text — Android 15+ can redact these for untrusted listeners
  local mko otl otp; settle 0.5; mko=$(mark)
  stim notif_otp "cmd notification post -t 'CI code' ci_otp_$RANDOM 'fastmoorci code 482913' >/dev/null"
  sleep 6; otl=$(p2_evt "$mko" TRIGGER 'type=notification_received' 1)
  if [ -n "$otl" ]; then otp="OTP-like post 'fastmoorci code 482913' → ${otl#* EVT }"; else otp="OTP-like post 'fastmoorci code 482913' → no TRIGGER in 6 s"; fi
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *"end_p2_notif"* ]] && [ "$neg" = 0 ] && [ "$priv" = ok ] && [ -z "$retry" ]; then
    result p2_notification_received PASS "$(lat) | logs=$(logs_) | non-matching post → runs=$neg | NOTIF_POSTED lines=$nposted (removed in 0.2.0) | $otp" "$conn | $tl"
  else result p2_notification_received FAIL "${retry:+$retry | }trig=$(tf tr_trig) run=$(tf tr_run) neg_runs=$neg privacy=$priv $(lat) logs=$(logs_) | $otp" "listener state in dumps/p2.txt | $conn | $(brief_trc) | $(p2_evt "$mk" 'TRIGGER|MACRO_RUN|MACRO_SKIP|NOTIF_LISTENER')"; fi
  del_macro p2_notif
}

# ---------------------------------------------------------------- app_opened / app_closed (usage access via appops only)
p2_usage() {
  local ap0 ap1 mk mk2 t0 need poll on pus0 pus1
  p2_wake
  # `adb install -g` also grants development permissions, incl. PACKAGE_USAGE_STATS → with appop "default" that already
  # counts as usage access (NeedAccess.usageAccess). A phone install (sideloaded APK / package installer) never grants it, so
  # revoke it first to reproduce the user's starting state.
  pus0=$(sh_ dumpsys package "$PKG" | grep -m1 'PACKAGE_USAGE_STATS: granted' | sed 's/^ *//')
  sh_ pm revoke "$PKG" android.permission.PACKAGE_USAGE_STATS >/dev/null 2>&1
  sh_ appops set "$PKG" GET_USAGE_STATS default >/dev/null 2>&1
  pus1=$(sh_ dumpsys package "$PKG" | grep -m1 'PACKAGE_USAGE_STATS: granted' | sed 's/^ *//')
  echo "usage access start: before=[${pus0:-not listed}] after revoke=[${pus1:-not listed}]" >> "$OUT/dumps/p2.txt"
  settle 2
  ap0=$(sh_ appops get "$PKG" GET_USAGE_STATS | tr '\n' ' ' | cut -c1-100)
  mk=$(mark)
  p2_imp p2_aopen "$(arr "$(obj app_opened app com.android.settings)")" '[]' "$(arr "$(L 'ao=${trigger_app}')" "$(L end_p2_aopen)")"
  p2_imp p2_aclose "$(arr "$(obj app_closed app com.android.settings)")" '[]' "$(arr "$(L 'ac=${trigger_app}')" "$(L end_p2_aclose)")"
  wait_evt "$mk" USAGE_ACCESS_NEEDED 15000; need=$WAIT_LINE; settle 1
  poll=$(p2_evt "$mk" USAGE_POLL); ap1=$(sh_ appops get "$PKG" GET_USAGE_STATS | tr '\n' ' ' | cut -c1-100)
  if [[ $ap0 == *": allow"* ]]; then
    result p2_usage_access_needed SKIP "appops before: $ap0" "usage access was already allowed, so the no-access path could not be observed"
  elif [ -n "$need" ] && [[ $ap1 != *": allow"* ]]; then
    result p2_usage_access_needed PASS "$need | USAGE_POLL: ${poll:-none} | appops GET_USAGE_STATS before=[$ap0] after=[$ap1] (no self-grant)" "app_opened + app_closed macros imported without usage access (install -g had granted PACKAGE_USAGE_STATS=[${pus0:-no}]; revoked → [${pus1:-not granted}])"
  else result p2_usage_access_needed FAIL "USAGE_ACCESS_NEEDED=${need:-none} | USAGE_POLL: ${poll:-none} | appops before=[$ap0] after=[$ap1] | PACKAGE_USAGE_STATS before=[${pus0:-no}] after revoke=[${pus1:-not granted}]" "expected USAGE_ACCESS_NEEDED and no automatic grant (0.2 review)"; fi
  sh_ appops set "$PKG" GET_USAGE_STATS allow >/dev/null
  sh_ am force-stop com.android.settings >/dev/null; key KEYCODE_HOME
  mk=$(mark)   # re-save → TriggerHub.refresh → service reconfigure re-checks usage access
  p2_imp p2_aopen "$(arr "$(obj app_opened app com.android.settings)")" '[]' "$(arr "$(L 'ao=${trigger_app}')" "$(L end_p2_aopen)")"
  wait_evt "$mk" USAGE_POLL 15000 "" 'state=on'; on=${WAIT_LINE:-none}
  settle 5   # first tick primes the foreground tracker without firing
  mk=$(mark); t0=$(now)
  stim aopen "am start -a android.settings.SETTINGS >/dev/null"
  wait_end "$mk" p2_aopen 20000 "$t0"; settle 0.3; trc "$mk" aopen app_opened p2_aopen
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == "ao=com.android.settings;end_p2_aopen" ]]; then
    result p2_app_opened PASS "$(lat) | $(p2_evt "$mk" APP_SWITCH 'type=app_opened') | logs=$(logs_)" "appops GET_USAGE_STATS allow → $on | am start Settings"
  else result p2_app_opened FAIL "trig=$(tf tr_trig) run=$(tf tr_run) $(lat) logs=$(logs_)" "$on | $(brief_trc) | $(p2_evt "$mk" 'APP_SWITCH|USAGE_POLL|TRIGGER|MACRO_SKIP')"; fi
  settle 2; mk2=$(mark); t0=$(now)
  stim aclose "input keyevent KEYCODE_HOME"
  wait_end "$mk2" p2_aclose 20000 "$t0"; settle 0.3; trc "$mk2" aclose app_closed p2_aclose
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == "ac=com.android.settings;end_p2_aclose" ]]; then
    result p2_app_closed PASS "$(lat) | $(p2_evt "$mk2" APP_SWITCH 'type=app_closed') | logs=$(logs_)" "KEYCODE_HOME while Settings was in front"
  else result p2_app_closed FAIL "trig=$(tf tr_trig) run=$(tf tr_run) $(lat) logs=$(logs_)" "$(brief_trc) | $(p2_evt "$mk2" 'APP_SWITCH|USAGE_POLL|TRIGGER|MACRO_SKIP')"; fi
  del_macro p2_aopen; del_macro p2_aclose
}

# ---------------------------------------------------------------- sms_received (emulator console)
p2_sms() {
  local mk mkn t0 comp eo sr sr2 neg leak
  mk=$(mark)
  p2_imp p2_sms "$(arr "$(obj sms_received from 5551234 text otp)")" '[]' "$(arr "$(L 'sf=${trigger_from}|${trigger_text}')" "$(L end_p2_sms)")"
  settle 1; comp=$(p2_evt "$mk" P2_COMPONENT 'name=SmsReceiver')
  mk=$(mark); t0=$(now); stim sms true
  eo=$(timeout 30 adb emu sms send 5551234 fastmoorci otp 42 2>&1 | tr -d '\r' | head -3 | paste -sd' ')
  wait_end "$mk" p2_sms 25000 "$t0"; settle 0.3; trc "$mk" sms sms_received p2_sms
  sr=$(p2_evt "$mk" SMS_RECEIVED)
  mkn=$(mark); timeout 30 adb emu sms send 5559999 fastmoorci otp 43 >/dev/null 2>&1; sleep 7
  neg=$(p2_count "$mkn" MACRO_RUN 'name=p2_sms( |$)'); sr2=$(p2_evt "$mkn" SMS_RECEIVED)
  leak=$(evt_since "$mk" | grep 'EVT SMS_RECEIVED' | grep -cE '5551234|5559999|fastmoorci')
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *end_p2_sms* ]] && [[ $sr == *senders=1* ]] && [ "$leak" = 0 ] && [ "$neg" = 0 ]; then
    result p2_sms_received PASS "$(lat) | $sr | logs=$(logs_) | other sender → SMS_RECEIVED ${sr2:-none}, runs=$neg | number/text in SMS_RECEIVED lines=$leak" "adb emu sms send 5551234 'fastmoorci otp 42' (console: $eo) | $comp"
  elif [ -z "$sr" ] && [[ $eo != *OK* ]]; then
    result p2_sms_received SKIP "console reply: ${eo:-none} | no SMS_RECEIVED" "the emulator console did not deliver the SMS, so the trigger could not be exercised"
  else result p2_sms_received FAIL "trig=$(tf tr_trig) run=$(tf tr_run) neg_runs=$neg leak=$leak $(lat) logs=$(logs_) | ${sr:-no SMS_RECEIVED}" "console: $eo | $comp | $(brief_trc)"; fi
  del_macro p2_sms
}

# ---------------------------------------------------------------- call_incoming / call_ended (emulator console)
p2_calls() {
  local mk mk2 t0 eo eo2 cs
  p2_imp p2_cin "$(arr "$(obj call_incoming number '')")" '[]' "$(arr "$(L 'cn=${trigger_number}')" "$(L end_p2_cin)")"
  p2_imp p2_cend "$(arr "$(obj call_ended number '')")" '[]' "$(arr "$(L 'ce=${trigger_number}|${trigger_missed}')" "$(L end_p2_cend)")"
  settle 1; mk=$(mark); t0=$(now); stim call true
  eo=$(timeout 30 adb emu gsm call 5551234 2>&1 | tr -d '\r' | head -2 | paste -sd' ')
  wait_end "$mk" p2_cin 25000 "$t0"; settle 0.3; trc "$mk" call call_incoming p2_cin
  cs=$(p2_evt "$mk" CALL_STATE)
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *end_p2_cin* ]]; then
    result p2_call_incoming PASS "$(lat) | ${cs:-no CALL_STATE} | logs=$(logs_)" "adb emu gsm call 5551234 (console: $eo)"
  elif [ -z "$cs" ] && [[ $eo != *OK* ]]; then result p2_call_incoming SKIP "console reply: ${eo:-none}" "the emulator console did not place the call"
  else result p2_call_incoming FAIL "trig=$(tf tr_trig) run=$(tf tr_run) $(lat) logs=$(logs_) | ${cs:-no CALL_STATE}" "console: $eo | $(brief_trc)"; fi
  settle 3; mk2=$(mark); t0=$(now); stim cend true
  eo2=$(timeout 30 adb emu gsm cancel 5551234 2>&1 | tr -d '\r' | head -2 | paste -sd' ')
  wait_end "$mk2" p2_cend 25000 "$t0"; settle 0.3; trc "$mk2" cend call_ended p2_cend
  cs=$(p2_evt "$mk2" CALL_STATE)
  if [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *end_p2_cend* ]]; then
    result p2_call_ended PASS "$(lat) | ${cs:-no CALL_STATE} | logs=$(logs_)" "adb emu gsm cancel 5551234 while ringing (missed call; console: $eo2)"
  elif [ -z "$cs" ] && [[ $eo2 != *OK* ]]; then result p2_call_ended SKIP "console reply: ${eo2:-none}" "the emulator console did not end the call"
  else result p2_call_ended FAIL "trig=$(tf tr_trig) run=$(tf tr_run) $(lat) logs=$(logs_) | ${cs:-no CALL_STATE}" "console: $eo2 | $(brief_trc)"; fi
  key KEYCODE_HOME; del_macro p2_cin; del_macro p2_cend
}

# ---------------------------------------------------------------- webhook (loopback via adb forward; untrusted Wi-Fi via nc)
p2_webhook() {
  local mk t0 srv d U code body hit c404 c405 c413 runs ip ncv out rj codes n429 rl off coff
  d="$OUT/dumps/webhook"; mkdir -p "$d"; U="http://127.0.0.1:$P2_HOOK_HOST_PORT/run"
  p2_imp p2_hook "$(arr "$(obj webhook token "$P2_TOKEN")")" '[]' "$(arr "$(L 'wq=${trigger_x}|${trigger_msg}|${trigger_method}')" "$(L end_p2_hook)")"
  mk=$(mark); bc WEBHOOK_ON
  if wait_evt "$mk" WEBHOOK_SERVER 15000 "" 'state=listening'; then srv="$WAIT_LINE"; else srv="no WEBHOOK_SERVER state=listening ($(p2_evt "$mk" 'WEBHOOK_SERVER|WEBHOOK_SWITCH'))"; fi
  timeout 15 adb forward "tcp:$P2_HOOK_HOST_PORT" tcp:8765 >/dev/null 2>&1
  # GET + query field
  settle 0.5; mk=$(mark); t0=$(now); stim hook_get true
  code=$(hcurl "$d/get.json" "$U/$P2_TOKEN?x=1"); body=$(head -c 300 "$d/get.json" 2>/dev/null)
  wait_end "$mk" p2_hook 20000 "$t0"; settle 0.3; trc "$mk" hook_get webhook p2_hook; hit=$(p2_evt "$mk" WEBHOOK_HIT)
  if [ "$code" = 202 ] && [[ $body == *'"ok":true'* && $body == *'"queued":true'* ]] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == "wq=1|"*"GET;end_p2_hook" ]] && [[ $hit == *peer=127.0.0.1* ]]; then
    result p2_webhook_get PASS "HTTP $code $body | $hit | curl→TRIGGER=$(tf tr_s2t)ms run=$(tf tr_dur)ms | logs=$(logs_)" "$srv | adb forward tcp:$P2_HOOK_HOST_PORT→8765, GET /run/<token>?x=1"
  else result p2_webhook_get FAIL "HTTP $code ${body:-no body} | ${hit:-no WEBHOOK_HIT} | run=$(tf tr_run) logs=$(logs_)" "$srv | $(brief_trc) | $(p2_evt "$mk" 'WEBHOOK_[A-Z]+|TRIGGER|MACRO_SKIP')"; fi
  # POST JSON body field
  settle 0.5; mk=$(mark); t0=$(now); stim hook_post true
  code=$(hcurl "$d/post.json" -X POST -H 'Content-Type: application/json' -d '{"msg":"hi"}' "$U/$P2_TOKEN"); body=$(head -c 300 "$d/post.json" 2>/dev/null)
  wait_end "$mk" p2_hook 20000 "$t0"; settle 0.3; trc "$mk" hook_post webhook p2_hook; hit=$(p2_evt "$mk" WEBHOOK_HIT)
  if [ "$code" = 202 ] && [[ $(logs_) == *"|hi|POST;end_p2_hook" ]]; then
    result p2_webhook_post_json PASS "HTTP $code $body | $hit | logs=$(logs_)" "POST application/json {\"msg\":\"hi\"} → \${trigger_msg}=hi"
  else result p2_webhook_post_json FAIL "HTTP $code ${body:-no body} | ${hit:-no WEBHOOK_HIT} | logs=$(logs_)" "$(brief_trc)"; fi
  # error codes (no run may happen)
  settle 0.5; mk=$(mark)
  c404=$(hcurl "$d/404.txt" "$U/$P2_BAD_TOKEN")
  c405=$(hcurl "$d/405.txt" -X PUT -d x "$U/$P2_TOKEN")
  head -c 17408 /dev/zero | tr '\0' a > "$d/17kb.bin"
  c413=$(hcurl "$d/413.txt" -X POST -H 'Content-Type: application/octet-stream' --data-binary @"$d/17kb.bin" "$U/$P2_TOKEN")
  sleep 2; runs=$(p2_count "$mk" MACRO_RUN 'name=p2_hook( |$)')
  if [ "$c404" = 404 ] && [ "$c405" = 405 ] && [ "$c413" = 413 ] && [ "$runs" = 0 ]; then
    result p2_webhook_errors PASS "wrong token → $c404, PUT → $c405, 17 KB body → $c413, macro runs=$runs" "bodies in dumps/webhook/"
  else result p2_webhook_errors FAIL "wrong token → $c404 (want 404), PUT → $c405 (405), 17 KB → $c413 (413), runs=$runs (0)" "$(p2_evt "$mk" 'WEBHOOK_[A-Z]+|MACRO_RUN' '' 6)"; fi
  # non-loopback source: connect from inside the guest to its own wlan0 address (Wi-Fi 'AndroidWifi' is not trusted)
  ip=$(ipv4); ip=${ip%/*}; ncv=$(sh_ 'command -v nc || echo none' | tail -1)
  if [ -z "$ip" ]; then result p2_webhook_untrusted_rejected SKIP "wlan0 has no IPv4" "Wi-Fi was down, no non-loopback address to call"
  elif [[ $ncv == *none* ]]; then result p2_webhook_untrusted_rejected SKIP "no nc in the guest ($ncv)" "no on-device client to make a non-loopback request"
  else
    settle 0.5; mk=$(mark)
    out=$(SH_T=20 sh_ "printf 'GET /run/$P2_TOKEN HTTP/1.0\r\n\r\n' | nc -w 3 $ip 8765; echo rc=\$?" | tr '\n' ' ' | cut -c1-200)
    wait_evt "$mk" WEBHOOK_REJECT 8000; rj=$WAIT_LINE; sleep 1; runs=$(p2_count "$mk" MACRO_RUN 'name=p2_hook( |$)')
    if [ -n "$rj" ] && [[ $out != *HTTP/* ]] && [ "$runs" = 0 ]; then
      result p2_webhook_untrusted_rejected PASS "$rj | reply: [${out}] (no HTTP response) | runs=$runs" "guest nc → $ip:8765 (wlan0, SSID AndroidWifi not trusted in Setup)"
    else result p2_webhook_untrusted_rejected FAIL "reject=${rj:-none} reply=[$out] runs=$runs" "guest nc → $ip:8765 | $(p2_evt "$mk" 'WEBHOOK_[A-Z]+|MACRO_RUN')"; fi
  fi
  # rate limit: 24 quick wrong-token requests from 127.0.0.1
  settle 0.5; mk=$(mark); codes=""
  for _ in $(seq 1 24); do codes+="$(hcurl /dev/null "$U/$P2_BAD_TOKEN") "; done
  n429=$(grep -o 429 <<<"$codes" | wc -l); rl=$(p2_evt "$mk" WEBHOOK_REJECT 'why=rate' 1)
  local n404 n000 first000; n404=$(grep -o 404 <<<"$codes" | wc -l); n000=$(grep -o 000 <<<"$codes" | wc -l)
  first000=$(awk '{for(i=1;i<=NF;i++) if($i=="000"){print i; exit}}' <<<"$codes")
  if (( n429 >= 1 )) || { (( n000 >= 1 )) && [ -n "$rl" ] && [ "$(awk -v f="${first000:-0}" '{for(i=f;i<=NF;i++) if($i!="000"){print 1; exit}}' <<<"$codes")" != 1 ]; }; then
    result p2_webhook_rate_limit PASS "24 wrong-token GETs: 404×$n404 then refused×$n000 (from request #${first000:-–}: connection closed, no HTTP reply) 429×$n429 | ${rl:-no WEBHOOK_REJECT line}" "lockout after 10 wrong tokens/min per peer (1 earlier 404 in p2_webhook_errors counts); Webhook.acceptLoop closes locked-out peers before reading (RateLimit.allow) — the documented 429 is only sent if the lockout starts mid-request"
  else result p2_webhook_rate_limit FAIL "codes: $codes| no 429 and no lasting refusal" "$(p2_evt "$mk" 'WEBHOOK_[A-Z]+')"; fi
  # server off
  mk=$(mark); bc WEBHOOK_OFF; wait_evt "$mk" WEBHOOK_SERVER 10000 "" 'state=stopped'; off=$WAIT_LINE
  settle 1; coff=$(hcurl /dev/null "$U/$P2_TOKEN")
  if [ -n "$off" ] && [ "$coff" = 000 ]; then result p2_webhook_off PASS "$off | GET after → HTTP $coff (no listener)" "WEBHOOK_OFF broadcast"
  else result p2_webhook_off FAIL "stopped=${off:-none} | GET after → HTTP $coff" "$(p2_evt "$mk" 'WEBHOOK_[A-Z]+')"; fi
  timeout 15 adb forward --remove "tcp:$P2_HOOK_HOST_PORT" >/dev/null 2>&1
  del_macro p2_hook
}

# ---------------------------------------------------------------- spoofed NFC intent + tokenless widget tap (both refused)
p2_spoofs() {
  local mk comp ao ig runs tags sk wt
  mk=$(mark)
  p2_imp p2_nfc "$(arr "$(obj nfc_tag tag_id '')")" '[]' "$(arr "$(L end_p2_nfc)")"
  settle 1; comp=$(p2_evt "$mk" P2_COMPONENT 'name=NfcActivity')
  mk=$(mark)
  ao=$(SH_T=20 sh_ "log -t FastmoorCI 'STIM nfc'; am start -n $PKG/.NfcActivity -a android.nfc.action.NDEF_DISCOVERED -d fastmoor:ci 2>&1" | grep -iE 'error|denial|exception' | head -2 | paste -sd' ')
  wait_evt "$mk" NFC_TAG_IGNORED 8000; ig=$WAIT_LINE; sleep 1
  runs=$(p2_count "$mk" MACRO_RUN 'name=p2_nfc( |$)'); tags=$(p2_count "$mk" NFC_TAG)
  if [ -n "$ig" ] && [ "$runs" = 0 ] && [ "$tags" = 0 ]; then
    result p2_nfc_spoof_ignored PASS "$ig | NFC_TAG lines=$tags runs=$runs" "am start NfcActivity NDEF_DISCOVERED fastmoor:ci without a Tag | $comp"
  elif [ -z "$ig" ] && [ "$runs" = 0 ] && [ -n "$ao" ]; then
    result p2_nfc_spoof_ignored PASS "am start refused: $ao | runs=$runs" "activity not reachable from shell | $comp"
  else result p2_nfc_spoof_ignored FAIL "ignored=${ig:-none} NFC_TAG=$tags runs=$runs am_start=[$ao]" "$comp | $(p2_evt "$mk" 'NFC_[A-Z_]+|MACRO_RUN|TRIGGER')"; fi
  del_macro p2_nfc
  p2_imp p2_wid "$(arr "$(obj widget)")" '[]' "$(arr "$(L end_p2_wid)")"
  settle 1; mk=$(mark)
  stim wid "am start -n $PKG/.ShortcutActivity -a com.lulabs.fastmoor.action.SHORTCUT --es macro_id p2_wid --es source widget --ei appWidgetId 1 >/dev/null"
  wait_evt "$mk" MACRO_SKIP 8000 "" 'reason=bad_shortcut_token'; sk=$WAIT_LINE; sleep 1
  wt=$(p2_count "$mk" WIDGET_TAP); runs=$(p2_count "$mk" MACRO_RUN 'name=p2_wid( |$)')
  if [ -n "$sk" ] && [ "$runs" = 0 ] && [ "$wt" = 0 ]; then
    result p2_widget_tap_no_token_refused PASS "$sk | WIDGET_TAP=$wt runs=$runs" "ShortcutActivity source=widget appWidgetId=1 without the macro token"
  else result p2_widget_tap_no_token_refused FAIL "skip=${sk:-none} WIDGET_TAP=$wt runs=$runs" "$(p2_evt "$mk" 'MACRO_[A-Z]+|WIDGET_TAP|TRIGGER')"; fi
  del_macro p2_wid
}

# ---------------------------------------------------------------- Quick Settings tile (cmd statusbar)
p2_tile() {
  local add mk t0 tc lbl rm
  p2_wake
  p2_imp p2_tile "$(arr "$(obj qs_tile slot 1 run_locked false)")" '[]' "$(arr "$(L 'ts=${trigger_slot}')" "$(L end_p2_tile)")"
  add=$(sh_ cmd statusbar add-tile "$PKG/.FastmoorTile1" | head -2 | paste -sd' '); settle 3
  mk=$(mark); t0=$(now); stim tile "cmd statusbar click-tile $PKG/.FastmoorTile1"
  wait_end "$mk" p2_tile 15000 "$t0"; settle 0.3; trc "$mk" tile qs_tile p2_tile; tc=$(p2_evt "$mk" TILE_CLICK)
  sh_ cmd statusbar expand-settings >/dev/null; settle 2.5; shot p2-qs-panel
  lbl="-"; if ui_dump p2-qs-panel >/dev/null; then lbl=$(python3 "$HERE/ui.py" all "$UI_XML" 'p2_tile|Fastmoor 1' 2>/dev/null | head -2 | cut -d' ' -f6- | paste -sd'|' | cut -c1-200); fi
  sh_ cmd statusbar collapse >/dev/null
  if [ -n "$tc" ] && [ "$(tf tr_trig)" = 1 ] && [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == *end_p2_tile* ]]; then
    result p2_qs_tile PASS "$tc | $(lat) | logs=$(logs_)" "cmd statusbar add-tile + click-tile FastmoorTile1 (add: ${add:-ok}) | QS panel label: ${lbl:-not found} (shots/p2-qs-panel.png)"
  elif [ -z "$tc" ] && [[ $add == *nknown* || $add == *rror* ]]; then
    result p2_qs_tile SKIP "add-tile: $add" "this image's 'cmd statusbar' can't add/click tiles headlessly"
  else result p2_qs_tile FAIL "tile_click=${tc:-none} trig=$(tf tr_trig) run=$(tf tr_run) logs=$(logs_)" "add: ${add:-} | $(brief_trc)"; fi
  mk=$(mark); sh_ cmd statusbar remove-tile "$PKG/.FastmoorTile1" >/dev/null; wait_evt "$mk" TILE_REMOVED 6000; rm=${WAIT_LINE:-no TILE_REMOVED}
  echo "p2_tile remove: $rm" >> "$OUT/dumps/p2.txt"
  del_macro p2_tile
}

# ---------------------------------------------------------------- speak (TextToSpeech engine present?)
p2_speak() {
  local q eng al ti
  q=$(sh_ cmd package query-services -a android.intent.action.TTS_SERVICE); printf '%s\n' "$q" > "$OUT/dumps/tts-services.txt"
  eng=$(printf '%s' "$q" | grep -oE 'packageName=[A-Za-z0-9_.]+' | sed 's/packageName=//' | sort -u | paste -sd, -)
  act1 p2_speak "$(arr "$(obj speak text 'Hello from Fastmoor CI' wait true)")" 60000
  al=$(p2_act "$RUN_MK" speak); ti=$(p2_evt "$RUN_MK" TTS_INIT)
  if [ -n "$eng" ] && [[ $(acts) == speak:true* ]] && [[ $ti == *ok=true* ]]; then
    result p2_speak PASS "engine(s)=$eng | $ti | $al | run=$(tf tr_dur)ms" "speak wait=true; audio itself is not verifiable (-noaudio)"
  elif [ -z "$eng" ] && [[ $al == *ok=false* ]] && [[ $(u_ "$al") == *"no text-to-speech engine"* ]]; then
    result p2_speak PASS "no TTS engine on this image (query-services TTS_SERVICE empty) → $al" "graceful refusal is the measured behaviour; speech itself needs an engine (nx_p2_tts_audible)"
  else result p2_speak FAIL "engines=[${eng:-none}] | ${ti:-no TTS_INIT} | ${al:-no ACTION} | acts=$(acts)" "$(brief_trc)"; fi
}

# ---------------------------------------------------------------- accessibility: tap_text / read_screen / wait_for_text
p2_a11y_on() { # → A11Y_LINE ("" when no A11Y_CONNECTED), A11Y_MS
  local v=$A11Y_SVC mk t0
  if [ "$A11Y_SET" = 0 ]; then A11Y_PREV=$(sget secure enabled_accessibility_services); A11Y_PREV_ON=$(sget secure accessibility_enabled); A11Y_SET=1; fi
  if [ -n "$A11Y_PREV" ] && [[ $A11Y_PREV != *FastmoorAccessibilityService* ]]; then v="$A11Y_PREV:$A11Y_SVC"; fi
  mk=$(mark); t0=$(now)
  sput secure enabled_accessibility_services "$v"; sput secure accessibility_enabled 1
  if wait_evt "$mk" A11Y_CONNECTED 20000 "$t0"; then A11Y_LINE=$WAIT_LINE; else A11Y_LINE=""; fi; A11Y_MS=$WAIT_MS
}
p2_a11y_restore() {
  [ "$A11Y_SET" = 1 ] || return 0
  if [ -n "$A11Y_PREV" ]; then sput secure enabled_accessibility_services "$A11Y_PREV"; else sh_ settings delete secure enabled_accessibility_services >/dev/null; fi
  sput secure accessibility_enabled "${A11Y_PREV_ON:-0}"
  echo "a11y restored: enabled_accessibility_services=[$(sget secure enabled_accessibility_services)] accessibility_enabled=$(sget secure accessibility_enabled)" >> "$OUT/dumps/p2.txt"
}
p2_screen() {
  local offl lab nxt IFC IF steps w tt rs foc cand
  # negative: service off → refusal
  act1 p2_a11y_off "$(arr "$(obj tap_text text 'Nothing here')")" 20000
  offl=$(p2_act "$RUN_MK" tap_text)
  if [[ $offl == *ok=false* ]] && [[ $(u_ "$offl") == *"accessibility service is off"* ]]; then result p2_a11y_off_refused PASS "$offl" "tap_text with Fastmoor's accessibility service disabled"
  else result p2_a11y_off_refused FAIL "${offl:-no ACTION line} | acts=$(acts)" "$(brief_trc)"; fi
  p2_a11y_on
  if [ -n "$A11Y_LINE" ]; then result p2_a11y_connected PASS "$A11Y_LINE | settings put → connected ${A11Y_MS}ms" "enabled_accessibility_services=$A11Y_SVC + accessibility_enabled=1 (prev=[${A11Y_PREV}])"
  else result p2_a11y_connected FAIL "no A11Y_CONNECTED within 20 s" "enabled_accessibility_services now [$(sget secure enabled_accessibility_services)]"; fi
  # Settings home → wait_for_text / tap_text (exact) / wait_for_text on the next page / read_screen
  p2_wake; sh_ am force-stop com.android.settings >/dev/null; sh_ am start -a android.settings.SETTINGS >/dev/null; settle 3
  lab=""; nxt=""
  if ui_dump p2-settings-home >/dev/null; then
    # next-page marker must be a plain row: on API 34+ the "Airplane mode" SWITCH row is hidden from non-tool a11y services
    # (accessibilityDataSensitive, auto for filterTouchesWhenObscured views) — run 41256718014 read every other row of the page.
    for cand in 'Network & internet|Hotspot & tethering' 'Connected devices|Connection preferences' 'Apps|Default apps'; do
      if ui_has "^${cand%%|*}\$" --exact; then lab=${cand%%|*}; nxt=${cand#*|}; break; fi
    done
  fi
  if [ -z "$lab" ]; then result p2_screen_actions SKIP "Settings home labels: $(python3 "$HERE/ui.py" texts "$UI_XML" 2>/dev/null | cut -d' ' -f5- | head -8 | paste -sd'|' | cut -c1-300)" "none of the expected Settings entries was on screen"; return; fi
  IFC="{\"type\":\"variable\",\"params\":{\"name\":\"p2scr\",\"op\":\"contains\",\"value\":\"$nxt\"},\"negate\":false}"
  IF="{\"type\":\"if\",\"params\":{},\"conds\":[$IFC],\"condMode\":\"all\",\"then\":[$(L scr_has_next)],\"otherwise\":[$(L scr_no_next)]}"
  steps=$(arr "$(obj wait_for_text text "$lab" seconds 10 save_to p2f1)" "$(obj tap_text text "$lab")" \
    "$(obj wait_for_text text "$nxt" seconds 10 save_to p2f2)" "$(obj read_screen save_to p2scr)" "$IF" "$(L 'f=${p2f1},${p2f2}')" "$(L 'scr=${p2scr}')")
  act1 p2_screen "$steps" 60000
  w=$(p2_act "$RUN_MK" wait_for_text 2); tt=$(p2_act "$RUN_MK" tap_text); rs=$(p2_act "$RUN_MK" read_screen)
  foc=$(focus); shot p2-screen-after-tap
  local L1 c1 c2 l2 l3; L1=$(logs_ | cut -c1-500)
  # control (no uiautomator in between — a dump rebinds the service): same connection, then after a service rebind
  act1 p2_scr2 "$(arr "$(obj wait_for_text text "$nxt" seconds 4 save_to p2g)" "$(obj read_screen save_to p2scr2)" "$(L 'g=${p2g} scr2=${p2scr2}')")" 30000
  c1=$(p2_act "$RUN_MK" read_screen); l2=$(logs_ | cut -c1-200)
  sput secure enabled_accessibility_services "${A11Y_PREV:-}"; [ -n "$A11Y_PREV" ] || sh_ settings delete secure enabled_accessibility_services >/dev/null; settle 2; p2_a11y_on
  run_agent p2_scr2 30000; c2=$(p2_act "$RUN_MK" read_screen); l3=$(logs_ | cut -c1-200)
  echo "p2_screen: run1 logs=[$L1] | control same connection: $c1 [$l2] | after rebind ($A11Y_LINE): $c2 [$l3]" >> "$OUT/dumps/p2.txt"
  local ctl="control on the same page: same a11y connection → $c1 ($(cut -d' ' -f1 <<<"$l2" | cut -c1-12)); after service rebind → $c2 ($(cut -d' ' -f1 <<<"$l3" | cut -c1-12))"
  if [[ $(acts) == *read_screen:true* ]] && [[ $L1 == "scr_has_next;f=true,true;scr="* ]] && [[ $(u_ "$tt") == *"tapped “$lab”"* ]]; then
    result p2_screen_actions PASS "$tt | $w | $rs | logs=$(cut -c1-160 <<<"$L1")… | focus after: $foc" "Settings home → wait_for_text '$lab' → tap_text '$lab' (exact) → wait_for_text '$nxt' → read_screen contains '$nxt' | $ctl"
  else result p2_screen_actions FAIL "logs=$(cut -c1-220 <<<"$L1") | ${tt:-no tap_text ACTION} | $w | $rs | focus: $foc" "$ctl | full texts in dumps/p2.txt"; fi
  del_macro p2_scr2
  key KEYCODE_HOME
}

# ---------------------------------------------------------------- tap_text exact: "Allow" next to "Don't allow" (API 33+)
p2_allow() {
  local pre mid post mk xy dlg tt
  if (( SDK < 33 )); then
    result p2_tap_text_allow_exact SKIP "sdk $SDK" "no POST_NOTIFICATIONS runtime dialog before API 33 (API 30 runtime dialogs say Allow / Deny, so no 'Don't allow' to confuse); exact matching is covered by p2_screen_actions"; return
  fi
  p2_imp p2_allow "$(TA p2_allow)" '[]' "$(arr "$(obj read_screen save_to p2dlg)" "$(L 'dlg=${p2dlg}')" "$(obj tap_text text Allow)" "$(L end_p2_allow)")"
  pre=$(notif_perm)
  sh_ pm revoke "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null
  sh_ pm clear-permission-flags "$PKG" android.permission.POST_NOTIFICATIONS user-set user-fixed >/dev/null 2>&1
  mid=$(notif_perm); settle 2
  mk=$(mark)
  open_fastmoor_tab Setup >/dev/null || true
  wait_evt "$mk" A11Y_CONNECTED 20000 || { p2_a11y_on; }   # revoke killed the process; the system rebinds the service
  xy=""; ui_dump p2-setup-notif >/dev/null || true
  xy=$(ui_find_scroll p2-setup-notif '^Allow notifications$' --exact --clickable) || {
    swipe_down; swipe_down; swipe_down; swipe_down; settle 1; ui_dump p2-setup-notif-top >/dev/null
    xy=$(ui_find_scroll p2-setup-notif2 '^Allow notifications$' --exact --clickable) || xy=""; }
  dlg="-"
  if [ -n "$xy" ]; then
    tap $xy
    if ui_wait p2-perm-dialog 8000 "^Don.t allow\$" --exact; then dlg=$(python3 "$HERE/ui.py" all "$UI_XML" '^(Allow|Don.t allow)$' --exact 2>/dev/null | cut -d' ' -f6- | paste -sd',' -); shot p2-allow-dialog; else dlg="no permission dialog"; fi
  fi
  if [ "$dlg" = "-" ] || [ "$dlg" = "no permission dialog" ]; then
    result p2_tap_text_allow_exact SKIP "POST_NOTIFICATIONS before=$pre after-revoke=$mid | Setup button found=${xy:+yes} | dialog: $dlg" "could not bring up the system 'Allow / Don't allow' dialog through Setup › Allow notifications"
  else
    run_agent p2_allow 20000; tt=$(p2_act "$RUN_MK" tap_text); local rsd sees; rsd=$(p2_act "$RUN_MK" read_screen); sees=$(logs_ | cut -d';' -f1 | cut -c1-200)
    settle 2; post=$(notif_perm); shot p2-allow-after
    echo "p2_allow: uiautomator buttons=[$dlg] | Fastmoor read_screen: $rsd | $sees | $tt" >> "$OUT/dumps/p2.txt"
    if [[ $(u_ "$tt") == *"tapped “Allow”"* ]] && [[ $tt != *Don* ]] && [ "$post" = true ]; then
      result p2_tap_text_allow_exact PASS "$tt | POST_NOTIFICATIONS $pre → revoked $mid → granted=$post after the tap" "dialog buttons (uiautomator): $dlg (shots/p2-allow-dialog.png); tap_text text=Allow (default match exact) | Fastmoor saw: $rsd"
    elif [[ $rsd == *permissioncontroller* ]] && [[ $tt == *"isn't_on_the_screen"* || $tt == *"isn't on the screen"* ]]; then
      result p2_tap_text_allow_exact SKIP "uiautomator sees buttons [$dlg]; Fastmoor's read_screen of the same window: $rsd ($sees) → $tt | POST_NOTIFICATIONS stays $post" "Fastmoor's tree of the permission dialog has no 'Allow' control while uiautomator's (an accessibility tool) has — consistent with Android 14+ accessibilityDataSensitive views being hidden from non-tool services (fastmoor_accessibility.xml isAccessibilityTool=false); a macro can't press system permission buttons here. Exact-vs-contains ranking is covered by p2_screen_actions + JVM tests"
    elif (( SDK >= 34 )) && [[ $rsd != *permissioncontroller* ]] && [[ $tt == *"isn't_on_the_screen"* || $tt == *"isn't on the screen"* ]] && [[ ${dlg^^} == *ALLOW* ]]; then
      # run 41256718014: Fastmoor's active-window read landed on the nav bar (launcher3 / systemui "Back"/"Home") — the whole
      # GrantPermissionsActivity window is absent from a non-tool service's window list on Android 14+.
      result p2_tap_text_allow_exact SKIP "uiautomator sees buttons [$dlg]; Fastmoor's view has no permission-dialog window at all: read_screen $rsd ($sees) → $tt | POST_NOTIFICATIONS stays $post" "the permission dialog window is hidden from non-tool accessibility services on Android 14+ (accessibilityDataSensitive, auto for filterTouchesWhenObscured views; fastmoor_accessibility.xml isAccessibilityTool=false); a macro can't press system permission buttons here (tap_text help says so)"
    else result p2_tap_text_allow_exact FAIL "${tt:-no tap_text ACTION} | Fastmoor read_screen: ${rsd:-none} ($sees) | POST_NOTIFICATIONS after=$post | acts=$(acts)" "dialog buttons (uiautomator): $dlg | $(brief_trc)"; fi
  fi
  [ "$(notif_perm)" = true ] || sh_ pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null
  key KEYCODE_HOME
}

# ---------------------------------------------------------------- geofence (emulator geo fix; LONGITUDE first)
p2_geo_push_start() {
  P2_GEO_FILE="$OUT/dumps/.geo_pos"; echo "$1 $2" > "$P2_GEO_FILE"
  ( while [ -f "$P2_GEO_FILE" ]; do read -r a b < "$P2_GEO_FILE" 2>/dev/null && timeout 10 adb emu geo fix "$a" "$b" >/dev/null 2>&1; sleep 2; done ) &
  P2_GEO_PID=$!; BG_PIDS+=("$P2_GEO_PID")
}
p2_geo_set() { echo "$1 $2" > "$P2_GEO_FILE"; timeout 10 adb emu geo fix "$1" "$2" >/dev/null 2>&1; }
geo_locs() { grep -oE 'Location\[[a-z]+ -?[0-9]+\.[0-9]+,-?[0-9]+\.[0-9]+' "$1" 2>/dev/null | sed 's/Location\[//' | sort -u; }
geo_inside() { # <dumpsys-location file> [provider-regex] → "prov lat,lon" entries inside the fence (≈200 m box)
  geo_locs "$1" | grep -E "^(${2:-[a-z]+}) " | awk -v la="$GEO_IN_LAT" -v lo="$GEO_LON" '{split($2,a,","); d1=a[1]-la; d2=a[2]-lo; if(d1<0)d1=-d1; if(d2<0)d2=-d2; if(d1<0.0018 && d2<0.0026) print}' | head -3 | paste -sd';' -
}
geo_dump() { sh_ dumpsys location > "$OUT/dumps/location-$1.txt" 2>&1; grep -iE -A3 'geofence|proximity' "$OUT/dumps/location-$1.txt" | head -40 >> "$OUT/dumps/p2-geofence.txt"; echo "--- ($1) providers' locations: $(geo_locs "$OUT/dumps/location-$1.txt" | head -8 | paste -sd';' -)" >> "$OUT/dumps/p2-geofence.txt"; }
p2_geo_stop() { rm -f "$P2_GEO_FILE"; [ -n "$P2_GEO_PID" ] && kill "$P2_GEO_PID" 2>/dev/null; P2_GEO_PID=""; }
p2_geo_restore() { if [ -z "$1" ] || [ "$1" = null ]; then sh_ settings delete global location_background_throttle_proximity_alert_interval_ms >/dev/null; else sput global location_background_throttle_proximity_alert_interval_ms "$1"; fi; }
p2_geofence() {
  local le eo mk t0 arm ini g arm2 ini2 fired runs F thr0 inf ins
  sh_ pm grant "$PKG" android.permission.ACCESS_FINE_LOCATION >/dev/null 2>&1; sh_ pm grant "$PKG" android.permission.ACCESS_BACKGROUND_LOCATION >/dev/null 2>&1
  sh_ cmd location set-location-enabled true >/dev/null 2>&1
  [ "$(sget secure location_mode)" = 3 ] || sput secure location_mode 3
  le="location_mode=$(sget secure location_mode)"
  # The framework GeofenceManager behind addProximityAlert polls location at max(this throttle, distance/speed); the
  # stock default is long (value recorded), so lower it for the test and restore it afterwards.
  thr0=$(sget global location_background_throttle_proximity_alert_interval_ms)
  sput global location_background_throttle_proximity_alert_interval_ms 5000
  le+=" proximity_throttle_ms=${thr0}→$(sget global location_background_throttle_proximity_alert_interval_ms)"
  eo=$(timeout 10 adb emu geo fix "$GEO_LON" "$GEO_OUT_LAT" 2>&1 | tr -d '\r' | paste -sd' ')
  p2_geo_push_start "$GEO_LON" "$GEO_OUT_LAT"; sleep 6
  F=$(arr "$(obj geofence event enter latitude "$GEO_IN_LAT" longitude "$GEO_LON" radius 200)")
  mk=$(mark)
  p2_imp p2_geo "$F" '[]' "$(arr "$(L 'ge=${trigger_event}')" "$(L end_p2_geo)")"
  wait_evt "$mk" 'GEOFENCE_ARM|GEOFENCE_NO_PERMISSION|GEOFENCE_LOCATION_OFF|GEOFENCE_ARM_FAIL' 15000; arm=$WAIT_LINE; ini=""
  if [[ $arm == *initial=unknown* ]]; then wait_evt "$mk" GEOFENCE_INITIAL 40000 "" 'macro=p2_geo( |$)'; ini=$WAIT_LINE; fi
  if [[ $arm != *"EVT GEOFENCE_ARM "* ]]; then
    result p2_geofence_enter FAIL "${arm:-no GEOFENCE_ARM in 15 s}" "location: $le | console: $eo"
    result p2_geofence_initial_inside SKIP "-" "fence never armed (see p2_geofence_enter)"; p2_geo_stop; p2_geo_restore "$thr0"; del_macro p2_geo; return
  fi
  geo_dump armed
  settle 3; mk=$(mark); t0=$(now); stim geo_in true; p2_geo_set "$GEO_LON" "$GEO_IN_LAT"
  wait_end "$mk" p2_geo 200000 "$t0"; settle 0.3; trc "$mk" geo_in geofence p2_geo
  g=$(p2_evt "$mk" 'GEOFENCE|GEOFENCE_INITIAL' 'macro=p2_geo( |$)')
  geo_dump after-enter; inf=$(geo_inside "$OUT/dumps/location-after-enter.txt" fused); ins=$(geo_inside "$OUT/dumps/location-after-enter.txt")
  if [ "$(tf tr_run)" = 1 ] && [[ $(logs_) == "ge=enter;end_p2_geo" ]]; then
    result p2_geofence_enter PASS "inside fix→TRIGGER=$(tf tr_s2t)ms | $g | logs=$(logs_)" "$arm ${ini:+| $ini} | armed ~1.1 km outside, then geo fix at the centre every 2 s | $le"
  elif [ -z "$inf" ]; then
    result p2_geofence_enter SKIP "no GEOFENCE in 200 s; dumpsys location has no fused fix inside the fence (inside fixes: ${ins:-none}; all: $(geo_locs "$OUT/dumps/location-after-enter.txt" | head -5 | paste -sd';' -))" "the framework proximity check never saw the device inside, so Fastmoor's enter path was not exercised; $arm | $le | dumps/p2-geofence.txt"
  else result p2_geofence_enter FAIL "run=$(tf tr_run) logs=$(logs_) | ${g:-no GEOFENCE line in 200 s} | fused fix inside: $inf" "$arm ${ini:+| $ini} | $le | $(p2_evt "$mk" 'GEOFENCE[A-Z_]*|TRIGGER|MACRO_SKIP' '' 5)"; fi
  # arming while already inside must not count as arriving
  mk=$(mark)
  p2_imp p2_geo_in "$F" '[]' "$(arr "$(L end_p2_geo_in)")"
  wait_evt "$mk" GEOFENCE_ARM 15000 "" 'macro=p2_geo_in( |$)'; arm2=$WAIT_LINE
  wait_evt "$mk" GEOFENCE_INITIAL 90000 "" 'macro=p2_geo_in( |$).*reason=initial_inside|reason=initial_inside.*macro=p2_geo_in( |$)'; ini2=$WAIT_LINE
  sleep 2; fired=$(p2_count "$mk" GEOFENCE 'macro=p2_geo_in( |$)'); runs=$(p2_count "$mk" MACRO_RUN 'name=p2_geo_in( |$)')
  if [ -n "$ini2" ] && [ "$fired" = 0 ] && [ "$runs" = 0 ]; then
    result p2_geofence_initial_inside PASS "$ini2 | fired GEOFENCE lines=$fired runs=$runs" "${arm2:-no ARM line} (armed while the fix was at the centre)"
  elif [ "$fired" != 0 ] || [ "$runs" != 0 ]; then
    result p2_geofence_initial_inside FAIL "fired=$fired runs=$runs | $(p2_evt "$mk" 'GEOFENCE[A-Z_]*' 'macro=p2_geo_in' 4)" "${arm2:-no ARM line}"
  else result p2_geofence_initial_inside SKIP "${arm2:-no ARM line} | no GEOFENCE_INITIAL reason=initial_inside in 90 s, fired=0 runs=0" "Fastmoor's arming read no location inside the fence (basis in the ARM line), so the initial-inside suppression path was not exercised; dumps/p2-geofence.txt"; fi
  geo_dump end; p2_geo_stop; p2_geo_restore "$thr0"; del_macro p2_geo; del_macro p2_geo_in
}

# ---------------------------------------------------------------- section entry + not-exercisable list
sec_p2() {
  p2_detect
  if [ "$P2" != 1 ]; then log "== (p2) skipped: versionCode=${P2_VC:-?} < 10 (Phase-1 APK)"; return 0; fi
  log "== (p2) Phase-2 coverage (versionCode=$P2_VC)"
  awake; p2_wake
  { echo "versionCode=$P2_VC"; sh_ dumpsys package "$PKG" | grep -E 'versionName=|permission\.(RECEIVE_SMS|READ_PHONE_STATE|READ_CALL_LOG|ACCESS_FINE_LOCATION|ACCESS_BACKGROUND_LOCATION|POST_NOTIFICATIONS|BLUETOOTH_CONNECT): granted' | sed 's/^ *//' | sort -u; } >> "$OUT/dumps/p2.txt"
  p2_notif
  p2_usage
  p2_sms
  p2_calls
  p2_webhook
  p2_spoofs
  p2_tile
  p2_speak
  p2_screen
  p2_geofence
  p2_allow
  p2_a11y_restore
  status_line after-p2
}
p2_nx() {
  nx p2_nfc_tag "Real NFC tags: no NFC hardware on the emulator. Only the anti-spoof guard was measured (p2_nfc_spoof_ignored: an intent without a Tag is ignored)."
  nx p2_bluetooth "bluetooth_connected / bluetooth_disconnected triggers: no Bluetooth peer on the emulator (JVM tests cover the matching)."
  nx p2_headphones "headphones trigger: HEADSET_PLUG is a protected broadcast and there is no virtual wired/USB/A2DP headset."
  nx p2_tts_audible "Audible speech: the emulator runs with -noaudio. p2_speak measures the TextToSpeech engine result only."
  nx p2_samsung_restricted "Samsung One UI 'Allow restricted settings' before sideloaded apps can get accessibility / notification access: AOSP images, and adb-installed apps are not restricted."
  nx p2_unlock_then_run "qs_tile with run_locked=false on a secure lock screen (unlockAndRun): the emulator lock screen is swipe-only and a PIN prompt can't be completed headlessly."
  nx p2_widget_place "Placing a home-screen widget (launcher picker / requestPinAppWidget sheet) and tapping it: needs launcher UI. Only the tokenless widget-tap spoof was measured (refused)."
  nx p2_webhook_lan "Webhook from another LAN host on a Wi-Fi network trusted by name in Setup, or over Tailscale (tun*, 100.64/10): the runner reaches the guest only through adb forward (loopback). The untrusted-Wi-Fi rejection was measured with an on-device client calling the wlan0 address."
  nx p2_sms_call_real "SMS and calls from a real network (dual SIM, RCS chat, caller ID from contacts): the emulator modem console (adb emu sms send / gsm call) was used."
  nx p2_geofence_real "Geofence timing with real GNSS / Wi-Fi location, in Doze and with the app in the background for hours: emulator geo fixes only."
  nx p2_selfgrant_ui "Setup › More permissions 'Turn on for me' / 'Allow for me' self-grant buttons: CI grants with adb (settings put / appops / cmd notification) instead."
}
