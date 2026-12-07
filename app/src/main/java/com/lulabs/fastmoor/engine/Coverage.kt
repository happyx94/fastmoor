package com.lulabs.fastmoor.engine

/**
 * Ids the engine implements, per kind. EngineTests asserts these equal the Registry phase-1 id sets, so adding a
 * Registry type without an engine implementation (or vice versa) fails the JVM test. Pure Kotlin.
 *
 * Where each is implemented:
 *  - triggers: TriggerHub (arming), FastmoorService (screen/unlock/power/battery/settings/adb_wifi_off/network callback),
 *    NetWatch + NetReceiver (wifi_connected/wifi_disconnected/network_changed after process death), Alarms + AlarmReceiver
 *    (time_of_day/interval), BootReceiver (boot, app_updated), ShortcutActivity (shortcut), Engine.runByName (agent).
 *  - constraints: Conditions.
 *  - actions: Runner (wait/if/set_var/log/run_macro/stop), Actions (device + http + keeper), MoreActions (settings/intents/sound/screen), ActionsAdb (self-ADB actions).
 */
object Coverage {
    val TRIGGERS: Set<String> = setOf(
        "boot", "app_updated", "wifi_connected", "wifi_disconnected", "network_changed", "setting_changed", "power_connected",
        "power_disconnected", "battery_level", "time_of_day", "interval", "screen_on", "screen_off", "unlocked",
        "shortcut", "agent", "adb_wifi_off",
    )

    val CONSTRAINTS: Set<String> = setOf(
        "wifi_connected", "charging", "battery_level", "time_between", "days_of_week", "screen_on", "variable",
        "setting_value", "adb_ready",
    )

    val ACTIONS: Set<String> = setOf(
        "wifi_set", "mobile_data_set", "airplane_set", "bluetooth_set", "tap", "swipe", "type_text", "key_event", "shell",
        "launch_app", "notify", "toast", "vibrate", "volume", "dnd", "brightness", "flashlight", "http", "wait", "if",
        "set_var", "log", "adb_wifi_ensure", "fixed_port", "run_macro", "stop", "adb_wifi_set", "usb_debugging", "settings_put",
        "force_stop", "open_url", "send_intent", "ringer_mode", "screen_timeout",
    )

    /** Actions executed inline by the Runner (control flow / variables), the rest go to Actions. */
    val RUNNER_ACTIONS: Set<String> = setOf("wait", "if", "set_var", "log", "run_macro", "stop")

    /** Actions that need the self-ADB link. */
    val ADB_ACTIONS: Set<String> = setOf(
        "wifi_set", "mobile_data_set", "airplane_set", "bluetooth_set", "tap", "swipe", "type_text", "key_event", "shell",
        "fixed_port", "force_stop",
    )

    /** Trigger types the foreground service listens for. */
    val SERVICE_TRIGGERS: Set<String> = setOf(
        "screen_on", "screen_off", "unlocked", "power_connected", "power_disconnected", "battery_level", "setting_changed",
        "adb_wifi_off", "wifi_connected", "wifi_disconnected", "network_changed",
    )

    val NETWORK_TRIGGERS: Set<String> = setOf("wifi_connected", "wifi_disconnected", "network_changed")

    // ---------------- Phase 2 (0.2.x) — EngineTests asserts these equal the Registry phase-2 id sets ----------------
    /** Phase-2 triggers owned by the TRIGGERS lane (add your ids here). Where each is implemented:
     *  notification_received → NotifListener (NotificationListenerService; P2Hub rebinds/unbinds it);
     *  app_opened/app_closed → P2Listeners usage polling (in FastmoorService); nfc_tag → NfcActivity;
     *  bluetooth_* / headphones → P2Listeners (FastmoorService); sms_received → SmsReceiver; call_* → PhoneStateReceiver
     *  (both manifest receivers, enabled by P2Hub only while needed); webhook → Webhook server (FastmoorService);
     *  geofence → P2Hub.Geofences proximity alerts → GeoReceiver. Matching: P2Match (PureTriggers.kt). */
    val TRIGGERS_P2_LANE: Set<String> = setOf("notification_received", "app_opened", "app_closed", "nfc_tag", "bluetooth_connected",
        "bluetooth_disconnected", "headphones", "sms_received", "call_incoming", "call_ended", "webhook", "geofence")

    /** Triggers-lane types that need the foreground service running (listeners / server / keeping the process warm). */
    val P2_SERVICE_TRIGGERS: Set<String> = setOf("app_opened", "app_closed", "bluetooth_connected", "bluetooth_disconnected",
        "headphones", "webhook") // not nfc_tag: the system's NFC dispatcher starts NfcActivity, no service needed

    /** Triggers-lane types served by manifest receivers that P2Hub enables only while an enabled macro needs them. */
    val P2_RECEIVER_TRIGGERS: Set<String> = setOf("sms_received", "call_incoming", "call_ended")

    /** Phase-2 triggers owned by the ACTIONS/SETUP lane: FastmoorTileService (qs_tile), FastmoorWidget + ShortcutActivity (widget). */
    val TRIGGERS_P2_UI: Set<String> = setOf("qs_tile", "widget")

    val TRIGGERS_P2: Set<String> get() = TRIGGERS_P2_LANE + TRIGGERS_P2_UI

    val CONSTRAINTS_P2: Set<String> = setOf()

    /** Phase-2 actions: P2Actions (engine/ActionsP2.kt) — speak via Speaker, screen actions via FastmoorAccessibilityService. */
    val ACTIONS_P2: Set<String> = setOf("speak", "tap_text", "read_screen", "wait_for_text")

    /** Phase-2 actions that need Fastmoor's accessibility service (Registry Need.ACCESSIBILITY). */
    val ACCESSIBILITY_ACTIONS: Set<String> = setOf("tap_text", "read_screen", "wait_for_text")
}
