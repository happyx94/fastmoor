# Fastmoor automation contract (app ⇄ CI ⇄ agents)

## Broadcasts (receiver `com.lulabs.fastmoor/.AutomationReceiver`, protected by INSTALL_PACKAGES — signature|privileged, not pm-grantable → only the adb shell user, root and system can send; changed from WRITE_SECURE_SETTINGS in 0.1.0 after review P1)
Send: `adb shell am broadcast -f 32 -n com.lulabs.fastmoor/.AutomationReceiver -a com.lulabs.fastmoor.action.<NAME> [extras]`

| NAME | extras | effect |
|---|---|---|
| `RUN` | `--es name <n>` | run macros whose trigger is `agent` with that name (`EVT AGENT_RUN name= matched=`) |
| `KEEPER_ON` / `KEEPER_OFF` | – | enable/disable the built-in "Keep Wireless debugging on" macro |
| `ENSURE` | `--ez force true` (optional) | run Keeper.ensure now |
| `FIXED_PORT_ON` / `FIXED_PORT_OFF` | – | setting for fixed port 5555; ON also opens it now via self-ADB |
| `PAIR` | `--es code 123456` `[--ei port N]` | self-pair with the Wireless-debugging pairing code (port found via NSD if omitted), then self-grant WRITE_SECURE_SETTINGS if missing |
| `GRANT_SELF` | – | `pm grant` WRITE_SECURE_SETTINGS over self-ADB |
| `STATUS` | – | log one `EVT STATUS` line |
| `AUTH_TIMEOUT` | `--ez disable true|false` | Settings.Global `adb_allowed_connection_time` = 0 / 604800000 |
| `RESET_NET_BACKOFF` | – | clear per-network backoff + loop guard |
| `IMPORT_MACRO` | `--es b64 <base64 JSON of one macro, MacroCodec.macroToMap format>` | insert/replace macro by id (`EVT MACRO_IMPORTED id= name= enabled=` / `EVT MACRO_IMPORT_FAIL err=`) |
| `DELETE_MACRO` | `--es id <id>` | delete a (non-built-in) macro (`EVT MACRO_DELETED id=`) |
| `SHELL_TEST` | `--es cmd "<shell cmd>"` | run a shell command over self-ADB (`EVT SHELL_OK out=` / `EVT SHELL_FAIL out=`) |
| `WEBHOOK_ON` / `WEBHOOK_OFF` | `--ei port N` (optional) | phase 2: webhook server switch (`EVT WEBHOOK_SWITCH on=`, then `WEBHOOK_SERVER state=`) |

## Log markers — logcat tag `Fastmoor`, message `EVT <NAME> k=v k=v` (values have spaces replaced by `_`)
Keeper (`keeper/Keeper.kt`):
- `ALREADY_ON reason=`, `NO_PERMISSION reason=`, `NO_WIFI reason=`, `LOOP_GUARD reason= (paused_s=|writes=)`
- `BACKOFF net=<key> reason= since_fail_s=`, `BACKOFF_RESET`
- `ENABLE_WRITE reason= net=<key> ok=<true|false>` → then `ENABLE_OK net= verify_ms=` or `NOT_STUCK net= verify_ms=` (+ `NEEDS_APPROVAL_NOTIFIED net=` once per network)

Self-ADB (`adb/SelfAdb.kt`):
- `PAIR_START port_hint=<n|nsd>`, `PAIR_OK port= peer=<guid>`, `PAIR_FAIL reason=`, `EKM_UNAVAILABLE sdk=`
- `GRANT_OK route=<self_adb|root> out=`, `GRANT_FAIL route= …`
- `TLS_PORT port=`, `TCPIP_SENT reply=`, `PORT5555_OK level=<adb|auth> [state=already]`, `PORT5555_FAIL (reason=|level=)`

Receivers / pairing: `AGENT_RUN`, `FIXED_PORT_SETTING on=`, `AUTH_TIMEOUT disable= ok= value=`, `SHELL_OK|SHELL_FAIL out=`, `PAIRING_WAIT`, `PAIRING_SERVICE_FOUND port=`
- `STATUS keeper=<true|false> perm=<true|false> wifi=<true|false> adbwifi=<0|1> usb=<0|1> ip=<a.b.c.d|-> tls=<port|-> fixed=<true|false> p5555=<closed|open|adb|auth> paired=<true|false> authtimeout=<value|default> sdk=<n>`

Engine (engine lane — required names):
- `APP_START`, `SERVICE_START`, `SERVICE_STOP`, `BOOT action=<LOCKED_BOOT_COMPLETED|BOOT_COMPLETED|MY_PACKAGE_REPLACED>`
- `TRIGGER type=<registry id> [k=v…]` (every fired trigger that matched ≥1 enabled macro)
- `MACRO_RUN name=<name> trigger=<type>` / `MACRO_SKIP name= reason=constraints`
- `ACTION type=<id> ok=<true|false> [msg=]` (one per executed step)
- `KEEPER_ON` / `KEEPER_OFF via=<ui|broadcast>`
- `CRASH thread= ex=<class:message>` (uncaught-exception handler, then rethrow)
- Also: `MACRO_SKIP reason=<already_running|rate_limit|busy|not_found>`, `MACRO_ERROR name= ex=`, `MACRO_CANCELLED name= ms=`,
  `STORE_CORRUPT`, `SSID_UNREADABLE`, `SERVICE_START_BLOCKED`, `LOG text=` (log action), `MACROS_IMPORTED count= vars=` (UI import),
  `DND_ACCESS_SELF_GRANTED` (dnd/ringer self-granted notification-policy access over self-ADB).

## Action ids added at 0.1.0 (scope widened to general automation, Oct 31 2026)
`stop` (halt this macro / cancel another), `adb_wifi_set` (on via Keeper.ensure force / off writes 0), `usb_debugging`,
`settings_put` (API first, `settings put` over self-ADB fallback), `force_stop` (self-ADB), `open_url` / `send_intent`
(foreground start → `am start` over self-ADB → "Tap to open" notification; broadcasts sent directly), `ringer_mode`,
`screen_timeout`, and `dnd` / `brightness` moved off ADB (notification-policy API / Settings.System with WRITE_SECURE_SETTINGS).
Trigger `app_updated` (MY_PACKAGE_REPLACED via BootReceiver). Implementation: `engine/ActionsMore.kt` (MoreActions).

## Phase 2 — actions lane (0.2.x): speak, Quick Settings tiles, widgets, accessibility screen actions
Action ids: `speak` (TextToSpeech; params text, wait=true|false, language BCP-47), `tap_text` (text, match=exact|word|contains — default exact;
the best match across windows wins: exact > whole words > contains, then tappable, then screen order; the ACTION line names
the text actually tapped; package, fallback=true → tap the node's bounds with a gesture when no clickable ancestor), `read_screen` (save_to var, package;
visible text of the active window, ≤4096 chars), `wait_for_text` (text, match, seconds 1–300, package, save_to → "true"/"false").
Trigger ids: `qs_tile` (slot 1–3, run_locked) — tile tap fires `qs_tile` with `slot=N` (+`locked=true` on the lock screen), conditions
checked; `widget` — targeted (data `macro_id`), fired by a home-screen widget tap when the bound macro has that trigger
(otherwise the widget runs the macro like a shortcut: `runNow(reason=widget, constraints checked)`).
Components: `.FastmoorTile1/2/3` (TileService), `.FastmoorWidgetSmall` / `.FastmoorWidgetWide` (AppWidgetProvider), `.WidgetConfigActivity`,
`.FastmoorAccessibilityService` (res/xml/fastmoor_accessibility.xml).
Log markers:
- `TTS_INIT ok=<bool> engine=<pkg|->` (engine created lazily, shut down after 60 s idle). speak failures: `ACTION type=speak ok=false msg=no text-to-speech engine`.
- `A11Y_CONNECTED`, `A11Y_DISCONNECTED` (service bound / unbound).
- `TILE_ADDED slot=`, `TILE_REMOVED slot=`, `TILE_CLICK slot= bound=<n> enabled=<n> locked=<bool>`, `TILE_OPEN_FAIL slot= ex=`.
- `WIDGET_BOUND id= macro= via=<config|pin>`, `WIDGET_DELETED id=`, `WIDGET_TAP id= macro=`.
- `SELF_GRANT what=<a11y|usage|notif_listener|runtime> route=<settings|self_adb> ok=<bool> [out=]` (Setup › More permissions one-tap grants).
- UI: `SETUP_GRANT row= ok=`, `PERM_REQUEST row= perms=<short names>`.

## Phase 2 — triggers lane (0.2.x): notifications, apps, NFC, Bluetooth, headphones, SMS, calls, webhook, places
Trigger ids (data keys → `${trigger_<key>}`): `notification_received` (params app, text, ignore_ongoing=true; data app, label, title,
text, ongoing), `app_opened` / `app_closed` (app; data app, label), `nfc_tag` (tag_id blank = any sticker tag — ISO-DEP cards without NDEF, i.e. bank/transit/ID cards, never match "any"; the manifest
only claims Ndef/NdefFormatable/MifareUltralight/NfcV tags and `fastmoor:` NDEF URIs; data tag_id hex, text, tech),
`bluetooth_connected` / `bluetooth_disconnected` (device = name contains or full address; data name, address), `headphones`
(state plugged|unplugged|any, kind any|wired|bluetooth|usb; data state, kind, name), `sms_received` (from, text; data from, text),
`call_incoming` / `call_ended` (number; data number — needs READ_CALL_LOG, `missed`), `webhook` (token; targeted; data = query +
JSON/form body fields, `body` for other bodies, `method`), `geofence` (event enter|exit, latitude, longitude, radius 100–100000 m;
targeted; data event, fence). Needs (Registry `Need`): NOTIF_ACCESS, USAGE_ACCESS, BLUETOOTH, SMS, PHONE, BACKGROUND_LOCATION, NFC,
WEBHOOK. Matching: `P2Match` in engine/PureTriggers.kt. Arming: TriggerHub → `P2Hub` (components, listener rebind, geofences) and
FastmoorService → `P2Listeners` (Bluetooth, headphones, usage polling, webhook server).
Webhook: off by default (`Webhook.setEnabled`, port 8765); `GET|POST http://<phone-ip>:<port>/run/<token>`. Answered only on this
phone (loopback, incl. `adb forward`), over Tailscale (local address on a `tun*` interface in 100.64/10 or fd7a:115c:a1e0::/48), and on
Wi-Fi networks the user trusted by name in Setup (reading the name needs Location); mobile data / other Wi-Fi / other VPNs are dropped
without a response (`WEBHOOK_REJECT why=network|untrusted_wifi|rate|conn`). → 202 `{"ok":true,"queued":true,"macro":"<name>"}` (queued:
the run can still be skipped by constraints, debounce or limits); 404 unknown token or path, 405, 411 chunked, 413 body > 16 KB,
431 headers > 8 KB, ≤2 open connections per peer, 503 busy. Rate limits (20/10 s per peer and 60/10 s total, charged at connect;
10 wrong tokens/min per peer): over a limit the connection is closed at accept time with no response (`WEBHOOK_REJECT why=rate`,
curl code 000); 429 only if the lockout starts between accept and the request line. Tokens never logged.
Log markers:
- `NOTIF_LISTENER state=<connected|disconnected>`. There is no per-notification line (0.2 review: it flooded the log); a matched notification shows as the macro's `TRIGGER` / `MACRO_RUN` lines (title/text logged only as lengths).
- `USAGE_POLL state=<on|paused|off|no_access>`, `APP_SWITCH type=<app_opened|app_closed> app=` (only for watched apps).
- `NFC_TAG id=<HEX> tech=<NfcA,…> ndef=<bool>` (every scan while an nfc_tag macro is on — copy the id from here).
- `BT_DEVICE state=<connected|disconnected> name=`, `HEADPHONES state=<plugged|unplugged> kind=<wired|bluetooth|usb> why=`.
- `SMS_RECEIVED senders= len=` (no number, no text), `CALL_STATE state=<IDLE|RINGING|OFFHOOK> prev= event=<call_incoming|call_ended|null>`.
- `WEBHOOK_SWITCH on=`, `WEBHOOK_SERVER state=<listening|stopped|error> port= [error=]`, `WEBHOOK_HIT macro=<id> peer= method= fields=`,
  `WEBHOOK_REJECT peer= why=network` (once a minute per peer).
- `GEOFENCE_ARM macro= radius= event= initial=<inside|outside|unknown> basis=<fix|previous|none> background=<bool> location_on=<bool>`,
  `GEOFENCE_DISARM macro=`, `GEOFENCE_NO_PERMISSION fences=`, `GEOFENCE_LOCATION_OFF fences=`, `GEOFENCE_ARM_FAIL macro= ex=`,
  `GEOFENCE event=<enter|exit> macro=` (fired), `GEOFENCE_INITIAL macro= event= reason=<initial_inside|initial_unknown|already_inside|
  already_outside|flap|current_fix> state=` (not fired). The initial state is decided at arm time from a ≤10-min-old fix (else the
  state before the re-arm, else a one-shot current fix); a transition within 3 min of the last fired one is treated as edge flapping.
- `P2_COMPONENT name=<SmsReceiver|PhoneStateReceiver|NfcActivity> on=<bool>`, `P2_RECEIVER_FAIL ex=`, `P2_LISTENERS_FAIL ex=`.
