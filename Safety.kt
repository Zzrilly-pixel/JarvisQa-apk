package com.erictech.jarvis.android.core

/**
 * What Jarvis may do on its own, what needs a yes first, and what it never does.
 * Port of showcase/tauri/sidecar/safety.mjs (RISKY_CLICK is copied verbatim) plus Android-specific rules.
 * Pure Kotlin so every rule is unit-tested (SafetyTest). When unsure, ask; never guess "safe".
 */
object Safety {
    enum class Level { SAFE, ASK, BLOCK }
    data class Verdict(val level: Level, val reason: String = "")

    /** Buttons that delete, pay, send or sign out: the user's yes is needed before tapping one (from safety.mjs). */
    val RISKY_CLICK = Regex("""(?:^|[^\p{L}])(delete|remove|erase|destroy|wipe|reset|deactivate|close (my |your )?account|cancel (my |your |the )?(subscription|plan|membership|account|order)|unsubscribe|pay|purchase|buy|place (the |your )?order|checkout|check out|confirm (payment|order|purchase|transfer)|send|transfer|withdraw|uninstall|empty trash|discard|sign out|log out|logout|format|revoke|publish|eliminar|borrar|pagar|comprar|enviar|cerrar sesi[oó]n|supprimer|effacer|payer|acheter|envoyer|se d[eé]connecter|d[eé]connexion|l[oö]schen|entfernen|bezahlen|kaufen|senden|abmelden|excluir|apagar|terminar sess[aã]o|elimina|cancella|paga|acquista|invia|esci|verwijderen|betalen|kopen|verzenden|uitloggen|afmelden|padam|hapus|bayar|beli|hantar|kirim|log keluar|nyahlanggan)(?![\p{L}])|删除|刪除|移除|清空|支付|付款|购买|購買|发送|發送|退出登录|登出|注销|削除|消去|支払|購入|送信|ログアウト|退会|삭제|결제|구매|전송|보내기|로그아웃""", RegexOption.IGNORE_CASE)

    /** Added for this port: Bengali labels (the original list has none). No word boundaries, as for CJK. */
    val RISKY_BN = Regex("ডিলিট|মুছ|পাঠান|সেন্ড|পেমেন্ট|পরিশোধ|কিনুন|ক্রয়|লগ ?আউট|সাইন ?আউট|আনইনস্টল|ট্রান্সফার|ক্যাশ ?আউট|বাতিল")

    fun isRiskyLabel(label: String?): Boolean {
        val s = label ?: return false
        return RISKY_CLICK.containsMatchIn(s) || RISKY_BN.containsMatchIn(s)
    }

    /** Which kind of risky click a label is ("Delete post" -> "delete"), so one yes covers that kind only. */
    fun riskyKind(label: String?): String? {
        val s = label ?: return null
        val m = RISKY_CLICK.find(s)
        if (m != null) return (m.groups[1]?.value ?: m.value).lowercase().replace(Regex("\\s+"), " ")
        return RISKY_BN.find(s)?.value
    }

    /**
     * Android's counterpart of HANDS_OFF in hands/main.swift (macOS terminals, password managers, system settings):
     * apps Jarvis never taps or types in, by package name.
     */
    val HANDS_OFF: Map<String, String> = mapOf(
        "com.termux" to "Termux", "com.termux.api" to "Termux:API",
        "com.bitwarden.mobile" to "Bitwarden", "com.x8bit.bitwarden" to "Bitwarden",
        "com.agilebits.onepassword" to "1Password", "com.onepassword.android" to "1Password",
        "com.lastpass.lpandroid" to "LastPass", "com.keepassdroid" to "KeePass",
        "com.google.android.packageinstaller" to "Package installer", "com.android.packageinstaller" to "Package installer",
        "com.samsung.android.packageinstaller" to "Package installer",
        "com.samsung.android.samsungpass" to "Samsung Pass",
    )

    /** Money apps: every tap in them asks first (the original asks before buy/pay/send; here the whole app is sensitive). */
    val FINANCIAL: Map<String, String> = mapOf(
        "com.bKash.customerapp" to "bKash", "com.konasl.nagad" to "Nagad", "com.dutchbangla.rocket" to "Rocket",
        "com.google.android.apps.nbu.paisa.user" to "Google Pay", "com.paypal.android.p2pmobile" to "PayPal",
        "com.google.android.apps.walletnfcrel" to "Google Wallet", "com.samsung.android.spay" to "Samsung Pay",
    )

    /** Jarvis never drives its own screen (it could approve its own confirmation or change its own keys). */
    const val OWN_PACKAGE = "com.erictech.jarvis.android"

    private const val OFF = "Phone control is off. Turn on \"Allow Jarvis to act on my phone\" in Settings first."

    /** Settings that gate everything else; defaults match the original (README: allowActions false, skipAllow false). */
    data class Policy(val allowActions: Boolean = false, val skipAllow: Boolean = false)

    private fun gate(pkg: String?, policy: Policy): Verdict? {
        if (!policy.allowActions) return Verdict(Level.BLOCK, OFF)
        if (pkg == OWN_PACKAGE) return Verdict(Level.BLOCK, "I don't operate my own screen.")
        HANDS_OFF[pkg ?: ""]?.let { return Verdict(Level.BLOCK, "I don't tap or type in $it.") }
        return null
    }

    /** A tap on an element with this label (text or description) in this app. */
    fun checkTap(label: String?, pkg: String?, policy: Policy): Verdict {
        gate(pkg, policy)?.let { return it }
        FINANCIAL[pkg ?: ""]?.let { return Verdict(Level.ASK, "Tap \"${label ?: "?"}\" in $it? It handles money.") }
        if (isRiskyLabel(label) && !policy.skipAllow) {
            return Verdict(Level.ASK, "Tap \"$label\"? It looks like ${riskyKind(label) ?: "a risky action"}.")
        }
        return Verdict(Level.SAFE)
    }

    /** A tap at screen coordinates: there is no label to judge, so only app-level rules apply. */
    fun checkTapAt(pkg: String?, policy: Policy): Verdict {
        gate(pkg, policy)?.let { return it }
        FINANCIAL[pkg ?: ""]?.let { return Verdict(Level.ASK, "Tap at that spot in $it? It handles money.") }
        return Verdict(Level.SAFE)
    }

    /** Typing: never into password fields, never in hands-off apps; money apps ask. */
    fun checkType(pkg: String?, isPassword: Boolean, policy: Policy): Verdict {
        gate(pkg, policy)?.let { return it }
        if (isPassword) return Verdict(Level.BLOCK, "That is a password field. I never type into those.")
        FINANCIAL[pkg ?: ""]?.let { return Verdict(Level.ASK, "Type into $it? It handles money.") }
        return Verdict(Level.SAFE)
    }

    /** Scroll, Back, Home, Recents, notifications, opening an app: reversible, but off unless actions are allowed. */
    fun checkNavigate(pkg: String?, policy: Policy): Verdict = gate(pkg, policy) ?: Verdict(Level.SAFE)

    /** Opening a link: web addresses only (no file:, content:, intent:, javascript: ...). */
    fun checkUrl(url: String, policy: Policy): Verdict {
        if (!policy.allowActions) return Verdict(Level.BLOCK, OFF)
        val u = url.trim().lowercase()
        if (!(u.startsWith("https://") || u.startsWith("http://"))) return Verdict(Level.BLOCK, "I only open http and https links.")
        return Verdict(Level.SAFE)
    }

    /** Tool arguments as they go in the activity log: anything typed becomes its length (from redactArgs in safety.mjs). */
    fun redactArgs(name: String, args: Map<String, Any?>): Map<String, Any?> {
        if (name == "type_text") return args.mapValues { (k, v) -> if (k == "text") "[${v?.toString()?.length ?: 0} chars]" else v }
        return args
    }
}
