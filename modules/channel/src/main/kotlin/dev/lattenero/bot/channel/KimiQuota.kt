package dev.lattenero.bot.channel

import dev.lattenero.bot.contracts.PyText
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * /quota's Kimi rung (owner's order, 9/12: the bot must show the Kimi plan's
 * quota too — it already serves OpenCode's meter, the Kimi Code plan was
 * the missing family).
 *
 * The plan's OWN meter, measured live on 9/12 against the app's
 * `kimi-code-intl` key: ONE Bearer GET to `<baseUrl>/usages` answers 200:
 * {"limits":[{"window":{"duration":300,"timeUnit":"TIME_UNIT_MINUTE"},
 *             "detail":{"limit":"100","used":"32","remaining":"68","resetTime":"…Z"}}],
 *  "usages":{"limit_5h":{"used_ratio":0.3174,"reset_time":"…Z"},
 *            "limit_month_total":{"used_ratio":0.699,"reset_time":"…Z"},
 *            "limit_month_code":{"used_ratio":0.699,"reset_time":"…Z"}}}
 * `used_ratio` is the USED share of its pool (0.3174 = 31.74 % used); the
 * card renders the REMAINING share (the owner's 23/11 order — every /quota
 * surface speaks «libre») while the used share drives the ⚠️/⛔ thresholds.
 * `limit_month_code` is a BREAKDOWN of the monthly pool (the Code share of
 * the same limit), so it rides a line of its own only when it differs from
 * the total — an equal share is noise, not news. The older count-based
 * shape (`limits[]` + a root `usage`) is still served by the provider; only
 * the rows whose window NAMES its own duration are read (300 min → the
 * 5-hour pool), never the undated root `usage` — an honest skip, not a
 * guessed label.
 *
 * Measured boundaries, kept honest: the international template is
 * api.kimi.ai (ZCode's `kimi-code-intl`), the China one api.kimi.com; the
 * rule's own baseUrl wins when the app carries one, the template's host is
 * the documented fallback. The endpoint's own window names are the labels
 * (`limit_5h` can only be READ, never inferred from a count).
 * The pure core (parse + render + rule pick) lives here; the effects
 * (provider file read, HTTP GET, clock) ride injected parameters (§7).
 */
@Suppress("TooManyFunctions") // the pure core: parse + render + rule pick, one home (§7)
object KimiQuota {

    /** The endpoint's suffix on the provider's base URL (measured 9/12). */
    const val USAGES_SUFFIX = "/usages"

    /** The two regional hosts behind the `kimi-code-intl` / China templates. */
    const val INTL_BASE_URL = "https://api.kimi.ai/coding/v1"
    const val CN_BASE_URL = "https://api.kimi.com/coding/v1"

    /** The card's plan label (the app calls the template Kimi Code). */
    const val LABEL = "Kimi Code"

    /** ZCode's provider ids name the family and (sometimes) the region. */
    private const val PROVIDER_MARK = "kimi"
    private const val INTL_MARK = "intl"

    /** The payload's own window names (the provider's ladder; unknown names go after). */
    private const val FIVE_H = "limit_5h"
    private const val WEEK = "limit_week"
    private const val MONTH_TOTAL = "limit_month_total"
    private const val MONTH_CODE = "limit_month_code"
    private const val UNKNOWN_WINDOW = "limit_other"

    /** The legacy counts' window units, converted to minutes (300 min = the 5-hour pool). */
    private const val MINUTES_UNIT = "TIME_UNIT_MINUTE"
    private const val HOURS_UNIT = "TIME_UNIT_HOUR"
    private const val DAYS_UNIT = "TIME_UNIT_DAY"
    private const val MIN_PER_HOUR = 60.0
    private const val HOURS_PER_DAY = 24.0
    private const val FIVE_HOURS = 5.0
    private const val WEEK_HOURS = 168.0

    private const val ALERT_PCT = 75.0
    private const val FULL_PCT = 100.0
    private const val PCT_SCALE = 100.0
    private const val RATIO_SCALE = 100.0

    /** One metered pool: its payload name, used share (0..100) and reset instant. */
    data class Window(val name: String, val usedPercent: Double, val resetMs: Long?)

    /** The endpoint's typed snapshot: the pools in the provider's ladder order. */
    data class Usage(val windows: List<Window>)

    /** Where to ask and with which key — the effects' argument pair. */
    data class Target(val url: String, val key: String, val plan: String)

    /**
     * The endpoint's response → typed snapshot. The ratio pools (`usages`)
     * are the truth when they carry a usable row; the legacy counts
     * (`limits[]`) answer the same question otherwise. A pool without a
     * `used_ratio` is not a meter row (skipped); no usable row → null (an
     * honest «no data», never an empty shell). Malformed JSON → null too.
     */
    @Suppress("ReturnCount") // one guard per unusable shape (the parser's honest nulls)
    fun parse(json: String): Usage? {
        val root = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
            ?: return null
        val pools = root.obj("usages")
            ?.mapNotNull { (name, value) -> (value as? JsonObject)?.let { pool(name, it) } }
            .orEmpty()
        val windows = pools.ifEmpty { legacy(root) }
        if (windows.isEmpty()) return null
        return Usage(windows.sortedBy { rank(it.name) })
    }

    /** A ratio pool: `used_ratio` (0..1) scaled to the card's used percent. */
    private fun pool(name: String, o: JsonObject): Window? =
        o.num("used_ratio")?.let { Window(name, it * RATIO_SCALE, o.str("reset_time")?.let(::instantMs)) }

    /** The provider's own ladder; unknown names go after, keeping the payload's order. */
    private fun rank(name: String): Int =
        WINDOW_ORDER.indexOf(name).let { i -> if (i < 0) WINDOW_ORDER.size else i }

    /**
     * The older count-based shape: `limits[]` rows whose window NAMES its
     * own duration. The root `usage` carries no window of its own, so it is
     * never rendered.
     */
    private fun legacy(root: JsonObject): List<Window> =
        (root["limits"] as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .mapNotNull { row ->
                val detail = row.obj("detail") ?: return@mapNotNull null
                val limit = detail.count("limit") ?: return@mapNotNull null
                val used = detail.count("used") ?: return@mapNotNull null
                if (limit <= 0.0) return@mapNotNull null
                Window(
                    name = legacyName(row),
                    usedPercent = used / limit * FULL_PCT,
                    resetMs = detail.str("resetTime")?.let(::instantMs),
                )
            }

    /** A legacy window's name from its own duration, in hours (300 min → limit_5h). */
    private fun legacyName(row: JsonObject): String {
        val window = row.obj("window")
        val minutes = window?.let { w ->
            val duration = w.num("duration")
            when (w.str("timeUnit")) {
                MINUTES_UNIT -> duration
                HOURS_UNIT -> duration?.times(MIN_PER_HOUR)
                DAYS_UNIT -> duration?.times(MIN_PER_HOUR * HOURS_PER_DAY)
                else -> null
            }
        }
        val hours = minutes?.div(MIN_PER_HOUR) ?: return UNKNOWN_WINDOW
        return when (hours) {
            FIVE_HOURS -> FIVE_H
            WEEK_HOURS -> WEEK
            else -> "limit_${fmtPct(hours)}h"
        }
    }

    /**
     * The card: the plan header, then one line per pool —
     * `⏱ 5 hours: 68.26% libre · resets 14:45`, `🗓 Monthly`, the Code
     * breakdown only when it differs, ⚠️ from 75% used and ⛔ at 100% used
     * (one vocabulary across /quota). The NUMBER is the REMAINING share
     * (the owner's 23/11 order); a missing reset prints nothing — never a
     * fake instant.
     */
    fun render(
        usage: Usage,
        plan: String = LABEL,
        nowMs: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        val total = usage.windows.firstOrNull { it.name == MONTH_TOTAL }
        return buildList {
            add("📊 <b>${PyText.esc(plan)}</b>")
            usage.windows
                .filter { w -> w.name != MONTH_CODE || total == null || w.usedPercent != total.usedPercent }
                .forEach { w -> add(line(w, nowMs, zone)) }
        }.joinToString("\n")
    }

    /** One pool's line: the free share, its reset and the used-based alert. */
    private fun line(w: Window, nowMs: Long, zone: ZoneId): String {
        val reset = w.resetMs?.let { " · resets ${fmtReset(it, nowMs, zone)}" } ?: ""
        val alert = when {
            w.usedPercent >= FULL_PCT -> " ⛔"
            w.usedPercent >= ALERT_PCT -> " ⚠️"
            else -> ""
        }
        return "${label(w.name)}: ${fmtPct(remainingPct(w.usedPercent))}% libre$reset$alert"
    }

    /**
     * The provider at hand is a Kimi one? The wiring asks BEFORE choosing
     * the direct leg: a Kimi conversation must never be served the OpenCode
     * or z.ai meter (and the other way round). Exact providerId first; an
     * id that NAMES kimi but has no exact rule (a renamed template) falls
     * back to the first Kimi rule — never to another family.
     */
    fun isKimiProvider(providerJson: String, providerId: String?): Boolean =
        ruleFor(providerJson, providerId)?.let(::isKimiRule) == true

    /**
     * The usage call for THIS provider: the rule's base URL (or the
     * template's regional host) + `/usages` and its api key. Null when the
     * provider is not Kimi or no key is configured — the ladder owns the
     * honest degrade.
     */
    @Suppress("ReturnCount") // one guard per unusable rule shape (not kimi / no key)
    fun resolve(providerJson: String, providerId: String?): Target? {
        val rule = ruleFor(providerJson, providerId) ?: return null
        if (!isKimiRule(rule)) return null
        val key = rule.obj("config")?.obj("access")?.str("apiKey")
            ?.takeIf { it.isNotEmpty() } ?: return null
        val base = rule.obj("config")?.obj("api")?.str("baseUrl")?.trim()?.trimEnd('/')
            ?.takeIf { it.isNotEmpty() } ?: defaultBase(providerId)
        val url = if (base.endsWith(USAGES_SUFFIX)) base else base + USAGES_SUFFIX
        return Target(url = url, key = key, plan = LABEL)
    }

    /**
     * The whole rung with the effects injected (§7): [providerJson] reads
     * the app's provider config (the wiring's edge), [fetch] is the Bearer
     * GET. Every failure — no file, no key, dead network, HTTP error, bad
     * shape — is an honest null (the ladder decides what to say); ONE
     * attempt, the retry is the user's next /quota.
     */
    // any failure IS the null verdict (the ladder owns the recovery)
    @Suppress("TooGenericExceptionCaught", "SwallowedException", "ReturnCount")
    suspend fun report(
        providerJson: () -> String?,
        providerId: String?,
        fetch: suspend (url: String, token: String) -> String,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val json = providerJson() ?: return null
        val target = resolve(json, providerId) ?: return null
        val raw = try {
            fetch(target.url, target.key)
        } catch (e: CancellationException) {
            throw e // cancellation is not a quota failure: the cancelled job must see it
        } catch (e: Exception) {
            return null // the ladder speaks the degrade — nothing raw flies to the user
        }
        val usage = parse(raw) ?: return null
        return render(usage, target.plan, nowMs)
    }

    // ── the provider config's rules (both files share this shape) ──

    @Suppress("ReturnCount") // one guard per unusable rule shape
    private fun ruleFor(providerJson: String, providerId: String?): JsonObject? {
        val pid = providerId?.takeIf { it.isNotEmpty() } ?: return null
        val rules = (runCatching { Json.parseToJsonElement(providerJson) }.getOrNull() as? JsonObject)
            ?.obj("config")?.obj("providerConfigRules")?.get("providerRules") as? JsonArray
            ?: return null
        val objects = rules.mapNotNull { it as? JsonObject }
        objects.firstOrNull { it.str("providerId") == pid }?.let { return it }
        if (!pid.contains(PROVIDER_MARK, ignoreCase = true)) return null
        return objects.firstOrNull(::isKimiRule)
    }

    private fun isKimiRule(rule: JsonObject): Boolean {
        val id = rule.str("providerId").orEmpty()
        val base = rule.obj("config")?.obj("api")?.str("baseUrl").orEmpty()
        return id.contains(PROVIDER_MARK, ignoreCase = true) ||
            base.contains("kimi.ai") ||
            base.contains("kimi.com")
    }

    /** The template's host when the app's rule carries no base URL. */
    private fun defaultBase(providerId: String?): String =
        if (providerId.orEmpty().contains(INTL_MARK, ignoreCase = true)) INTL_BASE_URL else CN_BASE_URL

    // ── formatting (the /quota card's own vocabulary, one law) ──

    private fun label(name: String): String = when {
        name == FIVE_H -> "⏱ 5 hours"
        name == WEEK -> "📅 Weekly"
        name == MONTH_TOTAL -> "🗓 Monthly"
        name == MONTH_CODE -> "🧩 Code"
        name.startsWith("limit_") && name.endsWith("h") ->
            "🔒 ${name.removePrefix("limit_").removeSuffix("h")} hours"
        else -> "🔒 ${name.removePrefix("limit_").replace('_', ' ').replaceFirstChar { it.uppercase() }}"
    }

    /** JSON ints stay ints (44 → "44"), a fraction keeps its decimal (44.5). */
    private fun fmtPct(pct: Double): String =
        if (pct == pct.toLong().toDouble()) pct.toLong().toString() else pct.toString()

    /** 100 − used, clamped, rounded to 2 decimals — Double subtraction grows
     *  tails (100.0 − 99.96 = 0.0400000000009) that have no place on a card. */
    private fun remainingPct(used: Double): Double =
        Math.round((FULL_PCT - used).coerceIn(0.0, FULL_PCT) * PCT_SCALE) / PCT_SCALE

    /** HH:MM when the reset lands today, dd/MM HH:MM otherwise (local zone). */
    private fun fmtReset(epochMs: Long, nowMs: Long, zone: ZoneId): String {
        val dt = Instant.ofEpochMilli(epochMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return if (dt.toLocalDate() == today) dt.format(TIME_FMT) else dt.format(DATE_TIME_FMT)
    }

    /** ISO-8601 UTC instants (with or without millis) → epoch ms; garbage → null. */
    private fun instantMs(text: String): Long? =
        runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()

    /** The legacy shape QUOTES its counts ("limit":"100") — unlike `used_ratio`. */
    private fun JsonObject.count(key: String): Double? =
        (this[key] as? JsonPrimitive)?.content?.toDoubleOrNull()

    private val WINDOW_ORDER = listOf(FIVE_H, WEEK, MONTH_TOTAL, MONTH_CODE)
    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm")
    private val DATE_TIME_FMT = DateTimeFormatter.ofPattern("dd/MM HH:mm")
}
