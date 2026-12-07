# Fastmoor emulator CI (`ci/`)

Proves, with measured values, that Fastmoor keeps Android's Wireless debugging on and that its
self-ADB link works — on real AOSP system images under GitHub Actions (KVM). Emulators need KVM; GitHub-hosted Linux runners have it.

## Files
| file | what |
|---|---|
| `app.apk` | APK under test (the workflow builds it from source with `tools/build_manual.sh all` and a throwaway debug key; locally, pass `APK=…`) |
| `e2e_layout.sh` | Layout checks (overlap, clipping, contrast) on each page; sourced by `run_e2e.sh` |
| `layout.py` | Layout analysis helper for `e2e_layout.sh` |
| `run_e2e.sh` | the harness: `bash ci/run_e2e.sh <api> <outdir>` (needs one booted emulator on `adb`) |
| `ui.py` | uiautomator XML helpers (find-by-text, checkbox state, pairing-dialog code/IP/port) |
| `summarize.py` | events.txt (deduped `Fastmoor: EVT` lines), crash scan, summary.json, `trace` (STIM→TRIGGER→MACRO_RUN→last EVT, device clock), `gaps` |
| `e2e_engine.sh` | sourced by run_e2e.sh: macro-engine coverage (IMPORT_MACRO test macros), UI smoke + dark mode, f3, not-exercisable list |
| `e2e_p2.sh` | sourced by run_e2e.sh: Phase-2 (0.2.x, versionCode ≥ 10) rows `p2_*`, run after the engine section; skipped for older APKs |
| `../.github/workflows/emulator-e2e.yml` | matrix API 30/34/35/36, `target: default`, `x86_64`, Galaxy Nexus profile |

Optional input `apis` = JSON list of API levels (default `[30, 34, 35, 36]`): `gh workflow run emulator-e2e.yml -f apis='[34,36]'`.
Job timeout 45 min.

## Checks (`results.tsv`: check, PASS|FAIL|SKIP, measured values, notes)
Host-side times use /proc/uptime (monotonic); engine latencies use the DEVICE logcat clock: every stimulus is sent in the same
`adb shell` call as `log -t FastmoorCI "STIM <tag>"`, then `summarize.py trace` measures STIM→`EVT TRIGGER`→`EVT MACRO_RUN`→last
EVT of that run. Polls every 250 ms with explicit timeouts. Device state is always read back (settings/dumpsys), never
inferred from `ok=true`.

| check | what is measured | needs |
|---|---|---|
| setup_boot / setup_wifi / install / launch / ui_tabs | boot facts, wlan0 IPv4, `adb install -r -g`, MainActivity resumed, bottom tabs Macros/Status/Log/Setup (screenshots) | – |
| a0_no_permission | ENSURE before the grant → `EVT NO_PERMISSION` | – |
| a1_not_stuck_notified | after `pm grant`, value 0, KEEPER_ON + ENSURE → `ENABLE_WRITE`, `NOT_STUCK`, `NEEDS_APPROVAL_NOTIFIED` (Android flips it back on a never-trusted network) | Wi-Fi |
| a2_approval_notification | `dumpsys notification --noredact` has `com.lulabs.fastmoor|2001|` | Wi-Fi |
| a3_system_prompt_ui | uiautomator finds Android's "Allow wireless debugging on this network?" prompt, ticks "Always allow on this network", taps Allow | Wi-Fi |
| a4_enabled_after_allow | ms from the Allow tap to `adb_wifi_enabled=1`; app lines; follow-up ENSURE → `ALREADY_ON` | a3 |
| a5_final_value | value 5 s later | a3 |
| d_external_disable | `settings put global adb_wifi_enabled 0` → ms until 1 again by itself (60 s) + EVT lines | engine (adb_wifi_off observer) |
| c_wifi_cycle | `svc wifi disable` 8 s → value; `svc wifi enable` → ms to wlan0 IPv4 and to `adb_wifi_enabled=1` (120 s) | engine (network trigger) |
| g1_pair | revoke WRITE_SECURE_SETTINGS; Settings › Developer options › Wireless debugging › Pair device with pairing code; read code + IP:port from the dialog; PAIR without port (NSD), retry with `--ei port` → `PAIR_OK` | API ≥ 31 (API 30 → `EKM_UNAVAILABLE` = SKIP) |
| g2_self_grant | `GRANT_OK route=self_adb` + `dumpsys package` granted=true | g1 |
| g3_shell | SHELL_TEST `id` → `SHELL_OK` with `uid=2000(shell)` | g1 |
| f1_fixed_port_app | FIXED_PORT_ON → `TCPIP_SENT` + `PORT5555_OK`; guest LISTEN :5555 before/after | g1 |
| f2_fixed_port_host | `adb forward tcp:15555 tcp:5555`, `adb connect 127.0.0.1:15555`, `getprop ro.build.version.sdk` | f1 |
| f3_5555_survives_wifi_off | after f1: `svc wifi disable`, wait adb_wifi_enabled=0 (20 s), SHELL_TEST `id` → SHELL_OK = Fastmoor's localhost:5555 fallback works with Wireless debugging off; LISTEN :5555 + STATUS recorded; confound: emulator adbd listens on :5555 from boot (34/35/36) | g1 |
| k_receiver_guard | static: runner `aapt2 dump xmltree` of the APK manifest (dumps/manifest-xmltree.txt) → AutomationReceiver `android:permission` must be `INSTALL_PACKAGES` (FAIL if `WRITE_SECURE_SETTINGS`, which any app can be pm-granted); the shell route still working is shown by every broadcast check | aapt2 on the runner (else SKIP) |
| ui_tabs / ui_controls / k_builtin_keeper | first launch: tabs by content-desc `<Name> tab` (each tap verified by that page's content: re-tapped up to 3×, the page is scrolled back to the top because it keeps its scroll position, and a system "<app> isn't responding" dialog over the screen is answered with Close app (Wait if the dialog is Fastmoor's own) and logged in dumps/system-dialogs.txt); a control on a page that was never reached counts as missing, the checkable Switch `Keep Wireless debugging on` (checked), New macro / Import macros / Export macros / Refresh status / Copy all events; STATUS keeper=true straight after install; shots/tab-*-light.png | – |
| cond_* (8) | time_between, days_of_week, wifi_connected, charging, battery_level, screen_on (negate), variable, setting_value: one macro whose constraint passes (MACRO_RUN + end log) and one that fails (`MACRO_SKIP reason=constraints`) | – |
| t_* (19) | agent (+unmatched name), shortcut_no_token_refused (`am start` of ShortcutActivity with macro_id but no per-macro token → `MACRO_SKIP reason=bad_shortcut_token`, 0 runs), setting_changed (global/secure/system), power_disconnected/connected, battery_level below/above, screen_off/on, unlocked (keyguard forced on with `cmd lock_settings set-disabled false`; SKIP only when the dump shows no keyguard after wake, since then Android sends no USER_PRESENT; the USER_PRESENT broadcast-history record — caller + receivers — is saved to dumps/user-present-broadcasts.txt), wifi_disconnected/connected, network_changed, interval (1 min: fire spacing 50–80 s; on a long gap the note lists macro saves made after the fire was due), time_of_day (next minute: delay; macro imports/deletes are held from 2.5 s before to 3.5 s after the target so APP BUG 3 can't eat the fire — logged in dumps/time-triggers.txt), alarm_due_save_race (APP BUG 3 on purpose: time_of_day t_race one minute after t_tod + an on-device loop that imports/deletes a dummy macro back-to-back (~20–30 ms per save) from 1 s before until 2 s after the target on the device clock; PASS = fired exactly once with ≥1 save between due time and delivery or an `ALARM_KEPT_DUE macro=t_race`, FAIL = lost or ran twice, SKIP = delivery beat the first save; dumps/race-eval.txt), adb_wifi_off (built-in keeper in d), boot (after reboot), app_updated (`adb install -r`) — STIM→TRIGGER→MACRO_RUN ms | – |
| x_* (31) | settings_put g/s/s, screen_timeout, brightness, adb_wifi_set, usb_debugging, wifi_set, mobile_data_set, airplane_set, bluetooth_set, key_event, tap, type_text, swipe, shell(+save_to/${var}), force_stop, launch_app, open_url, send_intent activity/broadcast, notify (id formula), toast, vibrate, volume (`cmd media_session volume`, API 30 falls back to dumpsys audio STREAM_MUSIC), ringer_mode (dumpsys audio `mode (external)` = AudioManager.getRingerMode(); `mode_ringer` keeps the internal mode, which stays VIBRATE for app-set silent since Android 9), dnd, flashlight, http LAN(10.0.2.2 runner)/WAN, wait, if/else, set_var, run_macro, stop, stop other (long macro started by a setting_changed trigger, because RUN broadcasts are held with goAsync until the macro ends and queue behind each other), log — each with the resulting state read back | ADB actions need g1 (API 30 → SKIP with the app's measured refusal) |
| ui_dark | API 34 only: `cmd uimode night yes`, mean luma per tab live and after relaunch vs light | – |
| nx_* | explicit list of what the emulator cannot exercise (also not-exercisable.txt) | – |
| b1_boot_restore | `adb reboot` → ms from `sys.boot_completed` to `adb_wifi_enabled=1` (240 s) without launching the app. SKIP (not PASS) only when the platform itself forgot the trusted network across the reboot: `wifiAP bssid=` present in dumpsys adb before, absent after, and the system approval prompt / app NEEDS_APPROVAL_NOTIFIED seen (dumps/dumpsys-adb-pre-reboot.txt, -after-boot.txt) | engine (boot trigger) |
| b2_boot_event | `EVT BOOT action=LOCKED_BOOT_COMPLETED|BOOT_COMPLETED` | engine |
| t_boot / t_app_updated | boot-trigger macro after the reboot; app_updated macro after `adb install -r` (+ BOOT action=MY_PACKAGE_REPLACED, WSS kept) | engine |
| b3_status_after_boot | STATUS `p5555=` / `fixed=` after reboot (FAIL if fixed=true and 5555 not answering ADB) | – |
| e_crash | `FATAL EXCEPTION` (Process: com.lulabs.fastmoor), `ANR in com.lulabs.fastmoor`, `EVT CRASH`, `logcat -b crash` entries across every capture — all must be 0 | – |

Keeper write budget: since 0.1.0 vc2 the loop guard (12 enable writes / 10 min → 15-min pause) also covers ENSURE force and the adb_wifi_set action, so the harness sends `RESET_NET_BACKOFF` (helper `rnb`, waits for `EVT BACKOFF_RESET`, logged in dumps/stimuli.txt) before d, c, b, f3, the Wi-Fi triggers, x_adb_wifi_set and the ADB action block. Keeper verdict waits (a1, d) accept `VERIFY_INTERRUPTED` / `WIFI_NOT_READY`; c waits 120 s and b1 240 s after Wi-Fi-on / boot_completed (≥ 60 s by design).

Setup-equivalent grants the harness makes (what the app's Setup page asks the user for): battery-optimisation whitelist
(`cmd deviceidle whitelist +pkg`), `appops set pkg SCHEDULE_EXACT_ALARM allow` (API ≥ 31); runtime permissions via `install -g`.

Phase 2 (`e2e_p2.sh`, `p2_*` rows): notification_received (`cmd notification allow_listener` + `cmd notification post`),
usage access (no appop → `USAGE_ACCESS_NEEDED`, then `appops set … GET_USAGE_STATS allow`) + app_opened / app_closed,
sms_received + call_incoming / call_ended via the emulator console (`adb emu sms send`, `adb emu gsm call|cancel`), webhook
(`WEBHOOK_ON`, host `adb forward tcp:18765 tcp:8765` — host 8765 is the x_http server — 202 / 404 / 405 / 413 / 429,
untrusted-Wi-Fi rejection with the guest's `nc` to its own wlan0 address, `WEBHOOK_OFF`), NFC intent without a Tag,
tokenless widget tap, Quick Settings tile (`cmd statusbar add-tile/click-tile`), speak (TTS engine listed by
`cmd package query-services -a android.intent.action.TTS_SERVICE`), accessibility actions (service enabled with
`settings put secure enabled_accessibility_services` + `accessibility_enabled 1`, restored at the end of the section),
geofence (`adb emu geo fix <lon> <lat>` pushed every 2 s; armed outside then moved in; armed inside → no fire) and, on
API 33+, tap_text "Allow" on the real POST_NOTIFICATIONS dialog (revoke → Setup › Allow notifications → macro taps).

Exit code 1 if any FAIL (job red). Remaining FAILs must be app behaviour with evidence, not harness bugs.

## Artifacts (`e2e-api<N>`)
`results.tsv`, `summary.json`, `events.txt`, `console.log`, `crash-report.txt`, `logcat/` (stream segments + `-d` and
`-b crash` snapshots before reboot and at the end), `ui/` (every uiautomator dump), `shots/` (launch, tabs, system
prompt, notification shade, Wireless debugging screen, pairing dialog), `dumps/` (device facts, Wi-Fi, notification,
`dumpsys adb`, broadcast replies, STATUS lines, Settings navigation).

## Emulator limits (what this cannot prove)
- Real "trusted network" semantics are per-BSSID; the emulator has one virtual AP (`AndroidWifi`), so roaming between
  networks and the per-network backoff across different Wi-Fi networks are not exercised.
- The emulator's adbd may already listen on guest tcp:5555 at boot (qemu adb transport); f1/f2 record the LISTEN state
  before FIXED_PORT_ON so a PASS that didn't need `tcpip` is visible in the notes.
- No fingerprint/biometrics, no OEM battery killers (Samsung/Xiaomi), no real radio.

## Pulling results locally
`gh run list` → `gh run view <run_id>` → `gh run download <run_id>`.

`APP BUG n` / `CI app bug n` comments in code and scripts name regressions the emulator CI caught; each check guards against that one coming back.
