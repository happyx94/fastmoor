# Fastmoor — architecture notes

Package `com.lulabs.fastmoor` · minSdk 30, targetSdk 34 (android-34 toolchain) ·
native Kotlin, **no AndroidX / no libraries**, programmatic UI (XML only for the home-screen widget layouts) · Kotlin 1.9.22 or 2.x, `-jvm-target 1.8`.
Source root: `app/src/main/java/com/lulabs/fastmoor/`.

## What the app is
MacroDroid-style automation: a **macro** = WHEN any trigger fires → IF constraints hold (all/any) → DO steps in order.
Built-in macro (first run, enabled): "Keep Wireless debugging on" (triggers boot, network_changed(wifi), adb_wifi_off,
interval 15 → steps adb_wifi_ensure, fixed_port(only_if_enabled)). Privileged actions (Wi-Fi/data/airplane/Bluetooth, tap/type,
shell, DND, brightness, fixed port) run over **self-ADB**: the app pairs with its own adbd once and then runs `shell:` commands.

## Key APIs (read the source for details)
- `engine.Registry` — every trigger/constraint/action type: `id, kind, title, category, description, params: List<ParamSpec>, needs: Set<Need>, phase, hidden, summary()`. `Registry.find(kind,id)`, `Registry.defaults(spec)`, `Registry.summary(kind,type,params)`.
  `ParamSpec(key,label,type: PType{TEXT,MULTILINE,INT,BOOL,CHOICE,TIME("HH:MM"),DAYS("1234567", 1=Mon),APP(package name; UI may also store "label"),VAR}, default, options, hint, optional, min, max)`.
- `engine.Model` — `Macro(id,name,enabled,triggers: List<Trig>,conds: List<Cond>,condMode "all"|"any",steps: List<Step>,builtin,createdAt)`, `Trig(type,params)`, `Cond(type,params,negate)`, `Step(type,params,conds,condMode,then,otherwise,enabled)` — `if` steps use conds/then/otherwise. `MacroCodec.encodeAll/decodeAll`, `MacroCodec.builtinKeepAdbWifi(now)`. Params are String→String; `${var}` substitution applies to every text param at run time.
- `engine.Engine` (public API; the UI calls it): `init, macros, get, save, delete, setEnabled, newId, vars, setVar, fire, runNow, runByName, keeperEnabled, setKeeperEnabled, addListener/removeListener`.
- `adb.SelfAdb` (blocking; call off the main thread, e.g. `core.Bg.adb.execute { }`): `isPaired, hasWriteSecureSettings, adbWifiEnabled, pairingSupported, wifiIpv4, tailscaleIpv4, currentTlsPort, pair(code, portHint), connect, linkReady, shell(cmd, timeoutMs) → Result(ok,message,output), grantSelf, grantWithRoot, rootAvailable, probeFixedPort → "closed"|"open"|"adb"|"auth", openFixedPort`, consts `GRANT_CMD, FIXED_PORT`.
- `keeper.Keeper`: `ensure(ctx, reason, force) → "ALREADY_ON"|"ENABLE_OK"|"NOT_STUCK"|"BACKOFF"|"LOOP_GUARD"|"NO_WIFI"|"NO_PERMISSION"`, `wifiState(ctx)`, `resetBackoff`, `devSettingsIntent()`.
- `PairingService.start(ctx)` — no-computer pairing via notification reply; `PairingService.running`.
- `core.EventLog.add(ctx, "NAME", "k" to v, …)` — persisted last 200 + logcat `Fastmoor: EVT NAME k=v`; `recent(ctx, 50)`, `addListener`. `core.Prefs.get(ctx)` (device-protected prefs; keys in Prefs). `ctx.de()` = device-protected context.
- `setAuthTimeoutDisabled(ctx, disable)` / `authTimeoutDisabled(ctx)` (AutomationReceiver.kt) — verified AOSP key `adb_allowed_connection_time` (0 = disabled; default 604800000).
- Automation broadcasts + logcat contract: `docs/AUTOMATION.md`.

## Build / compile check
`bash tools/build_manual.sh check` → aapt2 + kotlinc compile check (prints `KOTLIN OK` or the kotlinc errors).
`bash tools/build_manual.sh all` builds and signs `dist/Fastmoor-<VNAME>.apk` (debug key unless `KS`/`KS_PASS`/`KS_ALIAS` are set).
JVM unit tests (pure Kotlin only): `bash tools/jvm_test.sh` and `bash tools/engine_test.sh`.

## Style
Mobile-first, readable light + dark (WCAG AA ≥ 4.5:1 for text), 48dp touch targets, plain wording, no emoji-heavy UI.
Palette: light bg #F6F4EF, surface #FFFFFF, text #1B1F23, muted #4A5560, accent #0B6E6E (white text on accent);
dark bg #0F1416, surface #182024, text #E8ECEE, muted #A9B4BA, accent #5FD0C5 (text #0F1416 on accent). Icon colors: teal #0B4F55, cream #F3EBDD, amber #F2B544.
