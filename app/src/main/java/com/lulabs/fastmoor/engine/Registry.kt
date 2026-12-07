package com.lulabs.fastmoor.engine

/*
 * The single source of truth for every trigger / constraint / action type: id, title, category, parameter
 * schema (drives the generic editor UI), and requirements. Engine implementations MUST cover every id here;
 * the JVM test checks that. Pure Kotlin.
 */

enum class Kind { TRIGGER, CONSTRAINT, ACTION }

enum class PType { TEXT, MULTILINE, INT, BOOL, CHOICE, TIME, DAYS, APP, VAR }

/** Requirements shown in the editor and checked before running. */
enum class Need { ADB, WRITE_SECURE_SETTINGS, NOTIFICATIONS, EXACT_ALARM, LOCATION, NOTIF_POLICY, CAMERA_TORCH,
    /** Phase 2 (actions lane): Fastmoor's accessibility service is on (tap_text, read_screen, wait_for_text). */
    ACCESSIBILITY,
    /** Phase 2 (triggers lane): notification listener access, usage access, BLUETOOTH_CONNECT, RECEIVE_SMS,
     *  READ_PHONE_STATE (+ optional READ_CALL_LOG), ACCESS_BACKGROUND_LOCATION, NFC on, webhook server switched on.
     *  Labels / Settings actions / runtime permissions: NeedInfo (PureTriggers.kt); live state + intents: NeedAccess (P2Needs.kt). */
    NOTIF_ACCESS, USAGE_ACCESS, BLUETOOTH, SMS, PHONE, BACKGROUND_LOCATION, NFC, WEBHOOK,
}

class ParamSpec(
    val key: String,
    val label: String,
    val type: PType,
    val default: String = "",
    /** CHOICE options as value to label. */
    val options: List<Pair<String, String>> = emptyList(),
    val hint: String = "",
    val optional: Boolean = false,
    val min: Int? = null,
    val max: Int? = null,
)

class TypeSpec(
    val id: String,
    val kind: Kind,
    val title: String,
    val category: String,
    val description: String,
    val params: List<ParamSpec> = emptyList(),
    val needs: Set<Need> = emptySet(),
    /** Phase in which the type ships; the UI hides types with phase > current. */
    val phase: Int = 1,
    /** Hidden from the add-pickers (used by built-ins only). */
    val hidden: Boolean = false,
    val summary: (Map<String, String>) -> String = { "" },
)

object Registry {
    private val ON_OFF_TOGGLE = listOf("on" to "Turn on", "off" to "Turn off", "toggle" to "Toggle")
    private val TRANSPORTS = listOf("any" to "Any network", "wifi" to "Wi-Fi", "cellular" to "Mobile data",
        "ethernet" to "Ethernet", "vpn" to "VPN", "none" to "No network")
    private val NS = listOf("global" to "Global", "secure" to "Secure", "system" to "System")
    private val CMP = listOf("eq" to "equals", "ne" to "is not", "contains" to "contains", "gt" to "greater than", "lt" to "less than")
    private val BELOW_ABOVE = listOf("below" to "drops below", "above" to "rises above")
    const val DAYS_ALL = "1234567" // 1 = Monday … 7 = Sunday
    private val DAY_NAMES = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun daysText(d: String?): String {
        val s = d ?: DAYS_ALL
        if (s.isEmpty()) return "never"
        if (s == DAYS_ALL) return "every day"
        if (s == "12345") return "weekdays"
        if (s == "67") return "weekends"
        return s.mapNotNull { c -> c.digitToIntOrNull()?.takeIf { it in 1..7 }?.let { DAY_NAMES[it - 1] } }.joinToString(" ")
    }

    private fun onOff(p: Map<String, String>, what: String) = when (p["state"] ?: "on") {
        "off" -> "Turn $what off"; "toggle" -> "Toggle $what"; else -> "Turn $what on"
    }

    private fun ssid(p: Map<String, String>) = p["ssid"]?.takeIf { it.isNotBlank() }?.let { " “$it”" } ?: ""

    // phase 2 (triggers lane) summary helpers: APP param "app" (+ UI "label"), " containing “x”", “name” or a fallback.
    private fun p2App(p: Map<String, String>): String? = p["app"]?.trim()?.takeIf { it.isNotEmpty() }?.let { pk -> p["label"]?.trim()?.takeIf { it.isNotEmpty() } ?: pk }
    private fun p2Contains(v: String?): String = v?.trim()?.takeIf { it.isNotEmpty() }?.let { " containing “$it”" } ?: ""
    private fun p2Named(v: String?, any: String): String = v?.trim()?.takeIf { it.isNotEmpty() }?.let { "“$it”" } ?: any

    val triggers: List<TypeSpec> = listOf(
        TypeSpec("boot", Kind.TRIGGER, "Phone restarted", "Device", "Runs after the phone boots, even before you unlock it.") { "After a restart" },
        TypeSpec("app_updated", Kind.TRIGGER, "Fastmoor was updated", "Device", "Runs right after a new version of Fastmoor is installed.") { "After Fastmoor updates" },
        TypeSpec("wifi_connected", Kind.TRIGGER, "Wi-Fi connected", "Network", "Runs when the phone joins Wi-Fi.",
            listOf(ParamSpec("ssid", "Network name", PType.TEXT, optional = true, hint = "Blank = any Wi-Fi. Matching a name needs the location permission."))) { "Wi-Fi connected" + ssid(it) },
        TypeSpec("wifi_disconnected", Kind.TRIGGER, "Wi-Fi disconnected", "Network", "Runs when the phone leaves Wi-Fi.",
            listOf(ParamSpec("ssid", "Network name", PType.TEXT, optional = true, hint = "Blank = any Wi-Fi."))) { "Wi-Fi disconnected" + ssid(it) },
        TypeSpec("network_changed", Kind.TRIGGER, "Network changed", "Network", "Runs when the active network changes.",
            listOf(ParamSpec("transport", "Now on", PType.CHOICE, "any", TRANSPORTS))) { p ->
            val t = TRANSPORTS.firstOrNull { it.first == (p["transport"] ?: "any") }?.second ?: "any network"
            if ((p["transport"] ?: "any") == "any") "Network changed" else "Switched to $t"
        },
        TypeSpec("setting_changed", Kind.TRIGGER, "A setting changed", "Device", "Runs when an Android setting changes (Settings.Global/Secure/System).",
            listOf(ParamSpec("ns", "Table", PType.CHOICE, "global", NS), ParamSpec("key", "Setting key", PType.TEXT, hint = "e.g. adb_wifi_enabled"),
                ParamSpec("value", "New value", PType.TEXT, optional = true, hint = "Blank = any change"))) { p ->
            "${p["key"] ?: "?"} changed" + (p["value"]?.takeIf { it.isNotBlank() }?.let { " to $it" } ?: "")
        },
        TypeSpec("power_connected", Kind.TRIGGER, "Charger plugged in", "Battery", "Runs when power is connected.") { "Charger plugged in" },
        TypeSpec("power_disconnected", Kind.TRIGGER, "Charger unplugged", "Battery", "Runs when power is disconnected.") { "Charger unplugged" },
        TypeSpec("battery_level", Kind.TRIGGER, "Battery level", "Battery", "Runs once when the battery crosses a level.",
            listOf(ParamSpec("op", "When it", PType.CHOICE, "below", BELOW_ABOVE), ParamSpec("level", "Level %", PType.INT, "20", min = 1, max = 100))) { p ->
            "Battery ${if (p["op"] == "above") "rises above" else "drops below"} ${p["level"] ?: "20"}%"
        },
        TypeSpec("time_of_day", Kind.TRIGGER, "Time of day", "Time", "Runs at a set time on chosen days.",
            listOf(ParamSpec("time", "Time", PType.TIME, "08:00"), ParamSpec("days", "Days", PType.DAYS, DAYS_ALL)),
            needs = setOf(Need.EXACT_ALARM)) { p -> "At ${p["time"] ?: "08:00"}, ${daysText(p["days"])}" },
        TypeSpec("interval", Kind.TRIGGER, "Repeating timer", "Time", "Runs every few minutes. Android may delay timers under 15 minutes while the screen is off.",
            listOf(ParamSpec("minutes", "Every (minutes)", PType.INT, "15", min = 1, max = 1440))) { p -> "Every ${p["minutes"] ?: "15"} min" },
        TypeSpec("screen_on", Kind.TRIGGER, "Screen turned on", "Device", "Runs when the screen turns on.") { "Screen on" },
        TypeSpec("screen_off", Kind.TRIGGER, "Screen turned off", "Device", "Runs when the screen turns off.") { "Screen off" },
        TypeSpec("unlocked", Kind.TRIGGER, "Phone unlocked", "Device", "Runs when you unlock the phone.") { "Phone unlocked" },
        TypeSpec("shortcut", Kind.TRIGGER, "Home-screen shortcut", "Manual", "Adds a shortcut icon to your home screen that runs this macro.",
            listOf(ParamSpec("label", "Shortcut label", PType.TEXT, optional = true, hint = "Defaults to the macro name"))) { p ->
            "Home-screen shortcut" + (p["label"]?.takeIf { it.isNotBlank() }?.let { " “$it”" } ?: "")
        },
        TypeSpec("agent", Kind.TRIGGER, "Agent or adb command", "Manual",
            "Lets an AI agent or a computer run this macro: adb shell am broadcast -a com.lulabs.fastmoor.action.RUN --es name <name> -n com.lulabs.fastmoor/.AutomationReceiver",
            listOf(ParamSpec("name", "Name", PType.TEXT, hint = "Short name used in the command, e.g. lights-on"))) { p -> "Agent command “${p["name"] ?: ""}”" },
        TypeSpec("adb_wifi_off", Kind.TRIGGER, "Wireless debugging turned off", "Debugging", "Runs when Android switches Wireless debugging off.") { "Wireless debugging turned off" },
        // ---- phase 2 (actions lane): Quick Settings tile + home-screen widget ----
        TypeSpec("qs_tile", Kind.TRIGGER, "Quick Settings tile", "Manual",
            "Adds a button to your Quick Settings panel (swipe down from the top). Tapping the tile runs this macro if its conditions hold.",
            listOf(ParamSpec("slot", "Tile", PType.CHOICE, "1", listOf("1" to "Fastmoor 1", "2" to "Fastmoor 2", "3" to "Fastmoor 3")),
                ParamSpec("run_locked", "Run without unlocking", PType.BOOL, "false", hint = "Off = the phone asks you to unlock first")),
            phase = 2) { p -> "Quick Settings tile Fastmoor ${p["slot"]?.takeIf { it in setOf("1", "2", "3") } ?: "1"}" },
        TypeSpec("widget", Kind.TRIGGER, "Home-screen widget", "Manual",
            "Runs this macro when you tap its Fastmoor widget on the home screen. Add the widget from here or from your home screen's widget list.",
            phase = 2) { "Home-screen widget" },
        // ---- phase 2 (triggers lane): notifications, apps, NFC, Bluetooth, headphones, SMS, calls, webhook, places ----
        TypeSpec("notification_received", Kind.TRIGGER, "Notification received", "Apps",
            "Runs when an app posts a notification. Needs notification access (Setup). The app, title and text are available as \${trigger_app}, \${trigger_title} and \${trigger_text}.",
            listOf(ParamSpec("app", "From app", PType.APP, optional = true, hint = "Blank = any app"),
                ParamSpec("text", "Title or text contains", PType.TEXT, optional = true, hint = "Blank = any notification"),
                ParamSpec("ignore_ongoing", "Ignore ongoing notifications (music, timers, downloads)", PType.BOOL, "true")),
            setOf(Need.NOTIF_ACCESS), phase = 2) { p -> "When a notification from ${p2App(p) ?: "any app"} arrives" + p2Contains(p["text"]) },
        TypeSpec("app_opened", Kind.TRIGGER, "App opened", "Apps",
            "Runs when an app comes to the front. Needs usage access (Setup); Fastmoor checks every 2 seconds, only while the screen is on.",
            listOf(ParamSpec("app", "App", PType.APP)), setOf(Need.USAGE_ACCESS), phase = 2) { p -> "When ${p2App(p) ?: "an app"} opens" },
        TypeSpec("app_closed", Kind.TRIGGER, "App closed", "Apps",
            "Runs when you leave an app (another app or the home screen comes to the front). Needs usage access (Setup).",
            listOf(ParamSpec("app", "App", PType.APP)), setOf(Need.USAGE_ACCESS), phase = 2) { p -> "When ${p2App(p) ?: "an app"} closes" },
        TypeSpec("nfc_tag", Kind.TRIGGER, "NFC tag scanned", "Device",
            "Runs when you hold the phone to an NFC sticker or tag (screen on and unlocked). Bank, transit and ID cards are ignored. Every scan writes the tag's ID to the event log (NFC_TAG id=…) so you can copy it here.",
            listOf(ParamSpec("tag_id", "Tag ID", PType.TEXT, optional = true, hint = "Blank = any sticker tag. e.g. 04AABBCCDDEEFF from the event log")),
            setOf(Need.NFC), phase = 2) { p -> p["tag_id"]?.trim()?.takeIf { it.isNotEmpty() }?.let { "When NFC tag $it is scanned" } ?: "When any NFC tag is scanned" },
        TypeSpec("bluetooth_connected", Kind.TRIGGER, "Bluetooth device connected", "Network",
            "Runs when a Bluetooth device (headphones, car, watch…) connects. Needs Bluetooth access (Setup).",
            listOf(ParamSpec("device", "Device name contains", PType.TEXT, optional = true, hint = "Blank = any device. A full address (AA:BB:CC:…) also works.")),
            setOf(Need.BLUETOOTH), phase = 2) { p -> "When ${p2Named(p["device"], "any Bluetooth device")} connects" },
        TypeSpec("bluetooth_disconnected", Kind.TRIGGER, "Bluetooth device disconnected", "Network",
            "Runs when a Bluetooth device disconnects. Needs Bluetooth access (Setup).",
            listOf(ParamSpec("device", "Device name contains", PType.TEXT, optional = true, hint = "Blank = any device. A full address (AA:BB:CC:…) also works.")),
            setOf(Need.BLUETOOTH), phase = 2) { p -> "When ${p2Named(p["device"], "any Bluetooth device")} disconnects" },
        TypeSpec("headphones", Kind.TRIGGER, "Headphones plugged in or out", "Device",
            "Runs when wired, USB or Bluetooth headphones connect or disconnect.",
            listOf(ParamSpec("state", "When they are", PType.CHOICE, "plugged", listOf("plugged" to "Plugged in / connected", "unplugged" to "Unplugged / disconnected", "any" to "Either")),
                ParamSpec("kind", "Type", PType.CHOICE, "any", listOf("any" to "Any headphones", "wired" to "Wired", "bluetooth" to "Bluetooth", "usb" to "USB"))),
            phase = 2) { p ->
            val k = when (p["kind"]) { "wired" -> "wired "; "bluetooth" -> "Bluetooth "; "usb" -> "USB "; else -> "" }
            "When ${k}headphones are " + when (p["state"]) { "unplugged" -> "unplugged"; "any" -> "plugged in or out"; else -> "plugged in" }
        },
        TypeSpec("sms_received", Kind.TRIGGER, "Text message received", "Phone",
            "Runs when an SMS arrives. Needs SMS access (Setup). The sender and text are available as \${trigger_from} and \${trigger_text}.",
            listOf(ParamSpec("from", "From (number or name contains)", PType.TEXT, optional = true, hint = "Blank = anyone"),
                ParamSpec("text", "Text contains", PType.TEXT, optional = true, hint = "Blank = any text")),
            setOf(Need.SMS), phase = 2) { p -> "When a text " + (p["from"]?.trim()?.takeIf { it.isNotEmpty() }?.let { "from $it " } ?: "") + "arrives" + p2Contains(p["text"]) },
        TypeSpec("call_incoming", Kind.TRIGGER, "Incoming call", "Phone",
            "Runs when the phone starts ringing. Needs phone access (Setup); the caller's number (\${trigger_number}) also needs call log access.",
            listOf(ParamSpec("number", "From number", PType.TEXT, optional = true, hint = "Blank = any caller. Matching a number needs call log access.")),
            setOf(Need.PHONE), phase = 2) { p -> "When a call comes in" + (p["number"]?.trim()?.takeIf { it.isNotEmpty() }?.let { " from $it" } ?: "") },
        TypeSpec("call_ended", Kind.TRIGGER, "Call ended", "Phone",
            "Runs when a call ends or a ringing call stops (\${trigger_missed} is true for a missed call). Needs phone access (Setup).",
            listOf(ParamSpec("number", "With number", PType.TEXT, optional = true, hint = "Blank = any call. Matching a number needs call log access.")),
            setOf(Need.PHONE), phase = 2) { p -> "When a call ends" + (p["number"]?.trim()?.takeIf { it.isNotEmpty() }?.let { " with $it" } ?: "") },
        TypeSpec("webhook", Kind.TRIGGER, "Webhook (web request)", "Web",
            "Runs when a device on your home network or Tailscale calls this macro's secret URL (GET or POST http://<phone-ip>:<port>/run/<token>). Query and JSON or form fields become \${trigger_<name>}. Turn the webhook server on in Setup.",
            listOf(ParamSpec("token", "Secret token", PType.TEXT, optional = true, hint = "Created when you save. To get a new URL, replace it with the word new.")),
            setOf(Need.WEBHOOK), phase = 2) { "When the webhook URL is called" },
        TypeSpec("geofence", Kind.TRIGGER, "Arrive at or leave a place", "Location",
            "Runs when you enter or leave a circle around a point. Needs Precise location “all the time” (Setup) and Location turned on. Turning the macro on while you're already there doesn't count as arriving. 200 m or more works best. Tip: long-press a spot in Google Maps and paste the coordinates into Latitude.",
            listOf(ParamSpec("event", "When I", PType.CHOICE, "enter", listOf("enter" to "Arrive (enter)", "exit" to "Leave (exit)")),
                ParamSpec("latitude", "Latitude", PType.TEXT, hint = "e.g. 51.5007, or paste “51.5007, -0.1246”"),
                ParamSpec("longitude", "Longitude", PType.TEXT, optional = true, hint = "e.g. -0.1246"),
                ParamSpec("radius", "Radius (meters)", PType.INT, "200", min = GeoText.MIN_RADIUS, max = GeoText.MAX_RADIUS)),
            setOf(Need.LOCATION, Need.BACKGROUND_LOCATION), phase = 2) { p ->
            val pt = GeoText.point(p)?.let { String.format(java.util.Locale.US, "%.4f, %.4f", it.first, it.second) } ?: "a place"
            if (p["event"] == "exit") "When you leave ${p["radius"] ?: "200"} m around $pt" else "When you arrive within ${p["radius"] ?: "200"} m of $pt"
        },
    )

    val constraints: List<TypeSpec> = listOf(
        TypeSpec("wifi_connected", Kind.CONSTRAINT, "On Wi-Fi", "Network", "True while connected to Wi-Fi.",
            listOf(ParamSpec("ssid", "Network name", PType.TEXT, optional = true, hint = "Blank = any Wi-Fi. A name needs the location permission."))) { "On Wi-Fi" + ssid(it) },
        TypeSpec("charging", Kind.CONSTRAINT, "Charging", "Battery", "True while power is connected.") { "Charging" },
        TypeSpec("battery_level", Kind.CONSTRAINT, "Battery level", "Battery", "Compares the battery level.",
            listOf(ParamSpec("op", "Battery is", PType.CHOICE, "lt", listOf("lt" to "below", "gt" to "above")), ParamSpec("level", "Level %", PType.INT, "50", min = 0, max = 100))) { p ->
            "Battery ${if (p["op"] == "gt") "above" else "below"} ${p["level"] ?: "50"}%"
        },
        TypeSpec("time_between", Kind.CONSTRAINT, "Time window", "Time", "True between two times (can span midnight).",
            listOf(ParamSpec("from", "From", PType.TIME, "22:00"), ParamSpec("to", "To", PType.TIME, "07:00"))) { p -> "Between ${p["from"] ?: "22:00"} and ${p["to"] ?: "07:00"}" },
        TypeSpec("days_of_week", Kind.CONSTRAINT, "Days of the week", "Time", "True on chosen days.",
            listOf(ParamSpec("days", "Days", PType.DAYS, "12345"))) { p -> "On ${daysText(p["days"])}" },
        TypeSpec("screen_on", Kind.CONSTRAINT, "Screen is on", "Device", "True while the screen is on.") { "Screen on" },
        TypeSpec("variable", Kind.CONSTRAINT, "Variable check", "Logic", "Compares a variable with a value.",
            listOf(ParamSpec("name", "Variable", PType.VAR), ParamSpec("op", "Is", PType.CHOICE, "eq", CMP), ParamSpec("value", "Value", PType.TEXT, optional = true))) { p ->
            "${p["name"] ?: "?"} ${CMP.firstOrNull { it.first == (p["op"] ?: "eq") }?.second ?: "="} “${p["value"] ?: ""}”"
        },
        TypeSpec("setting_value", Kind.CONSTRAINT, "Setting value", "Device", "Compares an Android setting with a value.",
            listOf(ParamSpec("ns", "Table", PType.CHOICE, "global", NS), ParamSpec("key", "Setting key", PType.TEXT),
                ParamSpec("op", "Is", PType.CHOICE, "eq", CMP), ParamSpec("value", "Value", PType.TEXT, optional = true))) { p ->
            "${p["key"] ?: "?"} ${CMP.firstOrNull { it.first == (p["op"] ?: "eq") }?.second ?: "="} “${p["value"] ?: ""}”"
        },
        TypeSpec("adb_ready", Kind.CONSTRAINT, "ADB link ready", "Debugging", "True when Fastmoor can reach its own ADB (needed for system actions).") { "ADB link ready" },
    )

    private val STREAMS = listOf("media" to "Media", "ring" to "Ringer", "notification" to "Notifications", "alarm" to "Alarm", "call" to "Calls")
    private val DND = listOf("off" to "Off (all sounds)", "priority" to "Priority only", "alarms" to "Alarms only", "none" to "Total silence")
    private val KEYS = listOf("HOME" to "Home", "BACK" to "Back", "APP_SWITCH" to "Recent apps", "POWER" to "Power", "WAKEUP" to "Wake up",
        "SLEEP" to "Sleep", "VOLUME_UP" to "Volume up", "VOLUME_DOWN" to "Volume down", "VOLUME_MUTE" to "Mute", "MEDIA_PLAY_PAUSE" to "Play/pause",
        "MEDIA_NEXT" to "Next track", "MEDIA_PREVIOUS" to "Previous track", "ENTER" to "Enter", "CAMERA" to "Camera")

    val actions: List<TypeSpec> = listOf(
        TypeSpec("wifi_set", Kind.ACTION, "Wi-Fi on/off", "Connectivity", "Switches Wi-Fi.", listOf(ParamSpec("state", "Action", PType.CHOICE, "on", ON_OFF_TOGGLE)), setOf(Need.ADB)) { onOff(it, "Wi-Fi") },
        TypeSpec("mobile_data_set", Kind.ACTION, "Mobile data on/off", "Connectivity", "Switches mobile data.", listOf(ParamSpec("state", "Action", PType.CHOICE, "on", ON_OFF_TOGGLE)), setOf(Need.ADB)) { onOff(it, "mobile data") },
        TypeSpec("airplane_set", Kind.ACTION, "Airplane mode", "Connectivity", "Switches airplane mode.", listOf(ParamSpec("state", "Action", PType.CHOICE, "on", ON_OFF_TOGGLE)), setOf(Need.ADB)) { onOff(it, "airplane mode") },
        TypeSpec("bluetooth_set", Kind.ACTION, "Bluetooth on/off", "Connectivity", "Switches Bluetooth.", listOf(ParamSpec("state", "Action", PType.CHOICE, "on", ON_OFF_TOGGLE)), setOf(Need.ADB)) { onOff(it, "Bluetooth") },
        TypeSpec("tap", Kind.ACTION, "Tap the screen", "Screen", "Taps at a screen position (pixels).",
            listOf(ParamSpec("x", "X", PType.INT, "540", min = 0), ParamSpec("y", "Y", PType.INT, "1200", min = 0)), setOf(Need.ADB)) { p -> "Tap at ${p["x"] ?: "?"}, ${p["y"] ?: "?"}" },
        TypeSpec("swipe", Kind.ACTION, "Swipe", "Screen", "Swipes between two points.",
            listOf(ParamSpec("x1", "From X", PType.INT, "540"), ParamSpec("y1", "From Y", PType.INT, "1600"), ParamSpec("x2", "To X", PType.INT, "540"),
                ParamSpec("y2", "To Y", PType.INT, "600"), ParamSpec("ms", "Duration (ms)", PType.INT, "300", min = 1, max = 10000)), setOf(Need.ADB)) { "Swipe" },
        TypeSpec("type_text", Kind.ACTION, "Type text", "Screen", "Types text into the focused field.",
            listOf(ParamSpec("text", "Text", PType.TEXT)), setOf(Need.ADB)) { p -> "Type “${p["text"] ?: ""}”" },
        TypeSpec("key_event", Kind.ACTION, "Press a key", "Screen", "Sends a key press (Home, Back, media keys…).",
            listOf(ParamSpec("key", "Key", PType.CHOICE, "HOME", KEYS)), setOf(Need.ADB)) { p -> "Press ${KEYS.firstOrNull { it.first == p["key"] }?.second ?: p["key"] ?: "key"}" },
        TypeSpec("shell", Kind.ACTION, "Run adb shell command", "Advanced", "Runs a command as the adb shell user over Fastmoor's own ADB link, so it only works while that link is up (Fastmoor paired, Wireless debugging on). Output can be saved to a variable.",
            listOf(ParamSpec("command", "Command", PType.MULTILINE, hint = "e.g. cmd wifi status"), ParamSpec("save_to", "Save output to variable", PType.VAR, optional = true)),
            setOf(Need.ADB)) { p -> "Shell: ${(p["command"] ?: "").lineSequence().firstOrNull()?.take(40) ?: ""}" },
        TypeSpec("launch_app", Kind.ACTION, "Open an app", "Apps", "Launches an installed app.",
            listOf(ParamSpec("package", "App", PType.APP))) { p -> "Open ${p["label"]?.takeIf { it.isNotBlank() } ?: p["package"] ?: "app"}" },
        TypeSpec("notify", Kind.ACTION, "Show a notification", "Notify", "Posts a notification.",
            listOf(ParamSpec("title", "Title", PType.TEXT, "Fastmoor"), ParamSpec("text", "Text", PType.MULTILINE, optional = true)), setOf(Need.NOTIFICATIONS)) { p -> "Notify “${p["title"] ?: ""}”" },
        TypeSpec("toast", Kind.ACTION, "Pop-up message", "Notify", "Shows a short on-screen message.",
            listOf(ParamSpec("text", "Text", PType.TEXT))) { p -> "Pop-up “${p["text"] ?: ""}”" },
        TypeSpec("vibrate", Kind.ACTION, "Vibrate", "Notify", "Vibrates the phone.",
            listOf(ParamSpec("ms", "Duration (ms)", PType.INT, "300", min = 10, max = 5000))) { p -> "Vibrate ${p["ms"] ?: "300"} ms" },
        TypeSpec("volume", Kind.ACTION, "Set volume", "Sound", "Sets a volume level.",
            listOf(ParamSpec("stream", "Volume", PType.CHOICE, "media", STREAMS), ParamSpec("level", "Level %", PType.INT, "50", min = 0, max = 100))) { p ->
            "${STREAMS.firstOrNull { it.first == (p["stream"] ?: "media") }?.second ?: "Media"} volume ${p["level"] ?: "50"}%"
        },
        TypeSpec("dnd", Kind.ACTION, "Do Not Disturb", "Sound", "Sets Do Not Disturb. Needs Do Not Disturb access (Fastmoor grants it to itself over the ADB link if paired).", listOf(ParamSpec("mode", "Mode", PType.CHOICE, "priority", DND)), setOf(Need.NOTIF_POLICY)) { p ->
            "Do Not Disturb: ${DND.firstOrNull { it.first == (p["mode"] ?: "priority") }?.second ?: "?"}"
        },
        TypeSpec("brightness", Kind.ACTION, "Screen brightness", "Screen", "Sets brightness (0–100) or automatic.",
            listOf(ParamSpec("level", "Level %", PType.INT, "50", min = 0, max = 100), ParamSpec("auto", "Automatic brightness", PType.BOOL, "false")), setOf(Need.WRITE_SECURE_SETTINGS)) { p ->
            if (p["auto"] == "true") "Brightness: automatic" else "Brightness ${p["level"] ?: "50"}%"
        },
        TypeSpec("flashlight", Kind.ACTION, "Flashlight", "Device", "Turns the flashlight on or off.", listOf(ParamSpec("state", "Action", PType.CHOICE, "toggle", ON_OFF_TOGGLE))) { onOff(it, "the flashlight") },
        TypeSpec("http", Kind.ACTION, "Web request", "Web", "Calls a URL (GET/POST). The response can be saved to a variable.",
            listOf(ParamSpec("method", "Method", PType.CHOICE, "GET", listOf("GET" to "GET", "POST" to "POST", "PUT" to "PUT", "DELETE" to "DELETE")),
                ParamSpec("url", "URL", PType.TEXT, hint = "https://…"), ParamSpec("body", "Body", PType.MULTILINE, optional = true),
                ParamSpec("content_type", "Content type", PType.TEXT, "application/json", optional = true),
                ParamSpec("headers", "Extra headers (one per line, Name: value)", PType.MULTILINE, optional = true),
                ParamSpec("save_to", "Save response to variable", PType.VAR, optional = true))) { p -> "${p["method"] ?: "GET"} ${(p["url"] ?: "").take(40)}" },
        TypeSpec("wait", Kind.ACTION, "Wait", "Logic", "Pauses before the next action.",
            listOf(ParamSpec("seconds", "Seconds", PType.INT, "5", min = 0, max = 3600))) { p -> "Wait ${p["seconds"] ?: "5"} s" },
        TypeSpec("if", Kind.ACTION, "If / else", "Logic", "Runs actions only when conditions hold, with an optional else branch.") { "If …" },
        TypeSpec("set_var", Kind.ACTION, "Set variable", "Logic", "Sets a variable. Use \${name} in any text field to insert a variable.",
            listOf(ParamSpec("name", "Variable", PType.VAR), ParamSpec("op", "Operation", PType.CHOICE, "set", listOf("set" to "Set to", "append" to "Append", "add" to "Add number")),
                ParamSpec("value", "Value", PType.TEXT, optional = true))) { p -> "${p["name"] ?: "?"} ${if (p["op"] == "add") "+=" else if (p["op"] == "append") "append" else "="} ${p["value"] ?: ""}" },
        TypeSpec("log", Kind.ACTION, "Write to event log", "Logic", "Adds a line to Fastmoor's event log.", listOf(ParamSpec("text", "Text", PType.TEXT))) { p -> "Log “${p["text"] ?: ""}”" },
        TypeSpec("adb_wifi_ensure", Kind.ACTION, "Make sure Wireless debugging is on", "Debugging",
            "Turns Wireless debugging back on when on Wi-Fi; asks you once per new network if Android needs approval.", needs = setOf(Need.WRITE_SECURE_SETTINGS)) { "Keep Wireless debugging on" },
        TypeSpec("fixed_port", Kind.ACTION, "Open fixed ADB port 5555", "Debugging",
            "Asks adbd to also listen on port 5555 (unencrypted; for home LAN/Tailscale only). Needs in-app pairing.",
            listOf(ParamSpec("only_if_enabled", "Only if the fixed-port setting is on", PType.BOOL, "false")), setOf(Need.ADB)) { p ->
            if (p["only_if_enabled"] == "true") "Fixed port 5555 (if enabled in Settings)" else "Open fixed port 5555"
        },
        TypeSpec("run_macro", Kind.ACTION, "Run another macro", "Logic", "Runs another macro's actions.",
            listOf(ParamSpec("macro", "Macro name", PType.TEXT))) { p -> "Run “${p["macro"] ?: ""}”" },
        TypeSpec("stop", Kind.ACTION, "Stop macro", "Logic", "Stops this macro here (skips the remaining actions), or stops another running macro.",
            listOf(ParamSpec("macro", "Other macro's name", PType.TEXT, optional = true, hint = "Blank = stop this macro"))) { p ->
            p["macro"]?.takeIf { it.isNotBlank() }?.let { "Stop “$it”" } ?: "Stop this macro"
        },
        TypeSpec("adb_wifi_set", Kind.ACTION, "Wireless debugging on/off", "Debugging",
            "Switches Wireless debugging. If the built-in keeper macro is on, it switches it straight back on, so turn the keeper off first.",
            listOf(ParamSpec("state", "Action", PType.CHOICE, "on", listOf("on" to "Turn on", "off" to "Turn off"))), setOf(Need.WRITE_SECURE_SETTINGS)) { onOff(it, "Wireless debugging") },
        TypeSpec("usb_debugging", Kind.ACTION, "USB debugging on", "Debugging", "Turns on Developer options and USB debugging.",
            needs = setOf(Need.WRITE_SECURE_SETTINGS)) { "Turn USB debugging on" },
        TypeSpec("settings_put", Kind.ACTION, "Change a setting", "Advanced", "Writes any Android setting (Settings.Global/Secure/System). Wrong values can misconfigure the phone.",
            listOf(ParamSpec("ns", "Table", PType.CHOICE, "global", NS), ParamSpec("key", "Setting key", PType.TEXT, hint = "e.g. stay_on_while_plugged_in"),
                ParamSpec("value", "Value", PType.TEXT, optional = true)), setOf(Need.WRITE_SECURE_SETTINGS)) { p -> "Set ${p["key"] ?: "?"} = ${p["value"] ?: ""}" },
        TypeSpec("force_stop", Kind.ACTION, "Force stop an app", "Apps", "Force-stops an app over Fastmoor's own ADB link (only while that link is up).",
            listOf(ParamSpec("package", "App", PType.APP)), setOf(Need.ADB)) { p -> "Force stop ${p["label"]?.takeIf { it.isNotBlank() } ?: p["package"] ?: "app"}" },
        TypeSpec("open_url", Kind.ACTION, "Open a web page", "Apps", "Opens a link in your browser (or the app that handles it).",
            listOf(ParamSpec("url", "URL", PType.TEXT, hint = "https://…"))) { p -> "Open ${(p["url"] ?: "").take(40)}" },
        TypeSpec("send_intent", Kind.ACTION, "Send an intent", "Advanced", "Sends an Android intent to an activity, broadcast receiver or service.",
            listOf(ParamSpec("target", "Send to", PType.CHOICE, "broadcast", listOf("broadcast" to "Broadcast", "activity" to "Activity", "service" to "Service")),
                ParamSpec("action", "Action", PType.TEXT, optional = true, hint = "e.g. android.intent.action.VIEW"),
                ParamSpec("data", "Data URI", PType.TEXT, optional = true), ParamSpec("package", "Package", PType.TEXT, optional = true),
                ParamSpec("class", "Class", PType.TEXT, optional = true, hint = "Full class name, needs Package"),
                ParamSpec("extras", "Extras (one per line, key=value)", PType.MULTILINE, optional = true))) { p ->
            "Send ${p["target"] ?: "broadcast"} ${(p["action"]?.takeIf { it.isNotBlank() } ?: p["data"] ?: "").substringAfterLast('.').take(30)}"
        },
        TypeSpec("ringer_mode", Kind.ACTION, "Ringer mode", "Sound", "Sets the ringer to normal, vibrate or silent. Silent needs Do Not Disturb access.",
            listOf(ParamSpec("mode", "Mode", PType.CHOICE, "vibrate", RINGER))) { p -> "Ringer: ${RINGER.firstOrNull { it.first == (p["mode"] ?: "vibrate") }?.second ?: "?"}" },
        TypeSpec("screen_timeout", Kind.ACTION, "Screen timeout", "Screen", "Sets how long the screen stays on without a touch.",
            listOf(ParamSpec("seconds", "Turn off after", PType.CHOICE, "60", TIMEOUTS)), setOf(Need.WRITE_SECURE_SETTINGS)) { p ->
            "Screen timeout ${TIMEOUTS.firstOrNull { it.first == (p["seconds"] ?: "60") }?.second ?: (p["seconds"] + " s")}"
        },
        // ---- phase 2 (actions lane): speech + screen reading through Fastmoor's accessibility service ----
        TypeSpec("speak", Kind.ACTION, "Speak text", "Notify", "Reads text aloud with the phone's text-to-speech voice.",
            listOf(ParamSpec("text", "Text", PType.MULTILINE), ParamSpec("wait", "Wait until it finishes speaking", PType.BOOL, "true"),
                ParamSpec("language", "Language", PType.TEXT, optional = true, hint = "Blank = phone default. e.g. en-US, zh-TW")),
            phase = 2) { p -> "Say “${(p["text"] ?: "").lineSequence().firstOrNull()?.take(40) ?: ""}”" },
        TypeSpec("tap_text", Kind.ACTION, "Tap text on screen", "Screen",
            "Finds a button or label on the screen by its text (or its accessibility label) and taps it. An exact match always wins over a partial one, so “Allow” never taps “Don't allow” when both are shown; the log says what was actually tapped. Some system screens, such as permission prompts on Android 14 and later, hide their buttons from automation apps.",
            listOf(ParamSpec("text", "Text to find", PType.TEXT), ParamSpec("match", "Match", PType.CHOICE, "exact", MATCH),
                ParamSpec("package", "Only in this app", PType.APP, optional = true),
                ParamSpec("fallback", "If it isn't tappable, tap where it is", PType.BOOL, "true")),
            setOf(Need.ACCESSIBILITY), phase = 2) { p -> "Tap “${p["text"] ?: ""}”" + inApp(p) },
        TypeSpec("read_screen", Kind.ACTION, "Read the screen", "Screen",
            "Saves the text that's visible on the screen (up to 4,096 characters) into a variable.",
            listOf(ParamSpec("save_to", "Save text to variable", PType.VAR), ParamSpec("package", "Only in this app", PType.APP, optional = true)),
            setOf(Need.ACCESSIBILITY), phase = 2) { p -> "Read screen into ${p["save_to"]?.takeIf { it.isNotBlank() } ?: "?"}" + inApp(p) },
        TypeSpec("wait_for_text", Kind.ACTION, "Wait for text on screen", "Screen",
            "Waits until some text appears on the screen, or gives up after a timeout.",
            listOf(ParamSpec("text", "Text to wait for", PType.TEXT), ParamSpec("match", "Match", PType.CHOICE, "contains", MATCH),
                ParamSpec("seconds", "Give up after (seconds)", PType.INT, "10", min = 1, max = 300),
                ParamSpec("package", "Only in this app", PType.APP, optional = true),
                ParamSpec("save_to", "Save true/false to variable", PType.VAR, optional = true)),
            setOf(Need.ACCESSIBILITY), phase = 2) { p -> "Wait for “${p["text"] ?: ""}” (${p["seconds"] ?: "10"} s)" + inApp(p) },
    )

    private val MATCH get() = listOf("exact" to "Is exactly the text", "word" to "Contains it as whole words",
        "contains" to "Contains the text anywhere")
    private fun inApp(p: Map<String, String>): String =
        (p["label"]?.takeIf { it.isNotBlank() } ?: p["package"]?.takeIf { it.isNotBlank() })?.let { " in $it" } ?: ""

    private val RINGER get() = listOf("normal" to "Normal", "vibrate" to "Vibrate", "silent" to "Silent")
    private val TIMEOUTS get() = listOf("15" to "15 seconds", "30" to "30 seconds", "60" to "1 minute", "120" to "2 minutes", "300" to "5 minutes",
        "600" to "10 minutes", "1800" to "30 minutes")

    val all: List<TypeSpec> get() = triggers + constraints + actions

    fun find(kind: Kind, id: String): TypeSpec? = when (kind) {
        Kind.TRIGGER -> triggers; Kind.CONSTRAINT -> constraints; Kind.ACTION -> actions
    }.firstOrNull { it.id == id }

    fun defaults(spec: TypeSpec): Map<String, String> = spec.params.filter { it.default.isNotEmpty() }.associate { it.key to it.default }

    fun summary(kind: Kind, type: String, params: Map<String, String>): String =
        find(kind, type)?.let { s -> try { s.summary(params).ifBlank { s.title } } catch (e: Exception) { s.title } } ?: "Unknown ($type)"
}
