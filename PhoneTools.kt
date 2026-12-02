package com.erictech.jarvis.android.control

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.erictech.jarvis.android.core.Prefs
import com.erictech.jarvis.android.core.Safety
import com.erictech.jarvis.android.core.Safety.Level
import com.erictech.jarvis.android.core.ToolDecl
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * The agent's Android tools. Every one goes through [Safety] first (as every tool did through safety.mjs in the
 * desktop app), and a tool that can't do what was asked says so instead of pretending it worked.
 */
object PhoneTools {
    private fun obj(vararg props: Pair<String, String>, required: List<String> = emptyList()): JSONObject {
        val p = JSONObject()
        props.forEach { (k, d) ->
            p.put(k, JSONObject().put("type", if (d.startsWith("number:")) "number" else "string").put("description", d.removePrefix("number:")))
        }
        val o = JSONObject().put("type", "object").put("properties", p)
        if (required.isNotEmpty()) o.put("required", org.json.JSONArray(required))
        return o
    }

    val declarations: List<ToolDecl> = listOf(
        ToolDecl("read_screen", "Read what is on the phone screen right now as text: the app, visible labels, which are tappable/editable, and their positions (0-1000 across and down). Use before tapping and after each step to check it worked.", obj()),
        ToolDecl("tap", "Tap a visible button, link, tab or item by its text or description.", obj("text" to "The label as shown on screen", required = listOf("text"))),
        ToolDecl("tap_at", "Tap a spot by position when it has no label. x and y are 0-1000 across and down the screen (from read_screen or the shared screen picture).", obj("x" to "number:0-1000 across", "y" to "number:0-1000 down", required = listOf("x", "y"))),
        ToolDecl("type_text", "Type text into the focused text field, or the first text field on screen. Never works on password fields.", obj("text" to "What to type", "replace" to "Set to \"true\" to replace the field's content instead of adding to it", required = listOf("text"))),
        ToolDecl("scroll", "Scroll the main list or page.", obj("direction" to "up, down, left or right", required = listOf("direction"))),
        ToolDecl("press_key", "Press a system key.", obj("key" to "back, home, recents or notifications", required = listOf("key"))),
        ToolDecl("open_app", "Open an installed app by name (e.g. \"YouTube\", \"Notes\", \"Chrome\").", obj("name" to "The app's name as on the home screen", required = listOf("name"))),
        ToolDecl("open_url", "Open a web link (http or https) in the phone's browser.", obj("url" to "The full address", required = listOf("url"))),
        ToolDecl("wait", "Wait a moment for an app or page to load (at most 5 seconds).", obj("seconds" to "number:1-5")),
    )

    private fun noService() =
        "Phone control isn't switched on: Jarvis needs its Accessibility service enabled in Android Settings > Accessibility. Tell the user; don't pretend the action happened."

    suspend fun run(ctx: Context, name: String, args: JSONObject): String {
        val svc = JarvisAccessibilityService.instance
        val policy = Prefs.policy()
        val pkg = svc?.currentPackage()

        suspend fun gate(v: Safety.Verdict): String? {
            return when (v.level) {
                Level.BLOCK -> "Not done: ${v.reason}"
                Level.ASK -> if (svc == null) noService() else if (svc.askUser(v.reason)) null else "The user said no. Don't try it another way."
                Level.SAFE -> null
            }
        }

        return when (name) {
            "read_screen" -> svc?.describeScreen() ?: noService()
            "wait" -> { delay((args.optDouble("seconds", 1.0).coerceIn(0.5, 5.0) * 1000).toLong()); "Waited." }
            "tap" -> {
                if (svc == null) return noService()
                val wanted = args.optString("text")
                val actual = svc.labelFor(wanted) ?: return "I can't see \"$wanted\" on screen. Call read_screen and try the exact label."
                gate(Safety.checkTap(actual, pkg, policy))?.let { return it }
                if (svc.tapLabel(wanted)) "Tapped \"$actual\"." else "Tapping \"$actual\" didn't work."
            }
            "tap_at" -> {
                if (svc == null) return noService()
                gate(Safety.checkTapAt(pkg, policy))?.let { return it }
                if (svc.tapAt(args.optDouble("x").toFloat(), args.optDouble("y").toFloat())) "Tapped." else "The tap was not accepted."
            }
            "type_text" -> {
                if (svc == null) return noService()
                val field = svc.focusedOrFirstEditable() ?: return "There's no text field on screen to type into. Open or tap one first."
                gate(Safety.checkType(pkg, field.isPassword, policy))?.let { return it }
                val text = args.optString("text")
                if (svc.typeInto(field, text, args.optString("replace") == "true")) "Typed ${text.length} characters." else "That field didn't accept text."
            }
            "scroll" -> {
                if (svc == null) return noService()
                gate(Safety.checkNavigate(pkg, policy))?.let { return it }
                val d = args.optString("direction").lowercase()
                if (d !in listOf("up", "down", "left", "right")) return "Direction must be up, down, left or right."
                if (svc.scroll(d)) "Scrolled $d." else "Couldn't scroll."
            }
            "press_key" -> {
                if (svc == null) return noService()
                gate(Safety.checkNavigate(pkg, policy))?.let { return it }
                val k = args.optString("key").lowercase()
                if (svc.global(k)) "Pressed $k." else "Unknown or refused key \"$k\"."
            }
            "open_app" -> openApp(ctx, svc, args.optString("name"), pkg, policy)
            "open_url" -> {
                val url = args.optString("url")
                gate(Safety.checkUrl(url, policy))?.let { return it }
                try {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    (svc ?: ctx).startActivity(i)
                    "Opened the link."
                } catch (e: Exception) { "Couldn't open the link: ${e.message}" }
            }
            else -> "Unknown tool \"$name\"."
        }
    }

    private suspend fun openApp(ctx: Context, svc: JarvisAccessibilityService?, wanted: String, pkg: String?, policy: Safety.Policy): String {
        val v = Safety.checkNavigate(pkg, policy)
        if (v.level == Level.BLOCK) return "Not done: ${v.reason}"
        val pm = ctx.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(launcher, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
        val w = wanted.trim().lowercase()
        val hit = apps.firstOrNull { it.first.lowercase() == w } ?: apps.firstOrNull { it.first.lowercase().contains(w) }
            ?: return "No installed app matches \"$wanted\". Installed apps include: ${apps.map { it.first }.sorted().take(40).joinToString(", ")}."
        if (hit.second == Safety.OWN_PACKAGE) return "I'm already open."
        val intent = pm.getLaunchIntentForPackage(hit.second)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "${hit.first} has no launch screen."
        return try {
            (svc ?: ctx).startActivity(intent)
            delay(1200)
            "Opened ${hit.first}."
        } catch (e: Exception) {
            "Android refused to open ${hit.first} from the background (${e.javaClass.simpleName}). Ask the user to open it."
        }
    }

    fun accessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}
