package org.localmic.app.routing

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class PrefixTargetAction {
    DEFAULT_ROUTES,
    CUSTOM_WEBHOOK,
    ANDROID_INTENT,
    MARKDOWN_SAF_ONLY,
}

@Serializable
data class PrefixRouteRule(
    val id: String,
    val tag: String,
    val triggerPhrase: String,
    val actionType: PrefixTargetAction = PrefixTargetAction.DEFAULT_ROUTES,
    val targetWebhookUrl: String = "",
    val targetPackageName: String = "",
    val targetIntentAction: String = "android.intent.action.SEND",
    val targetUriTemplate: String = "",
    val enabled: Boolean = true,
)

data class PrefixParseResult(
    val rawText: String,
    val cleanText: String,
    val matchedRule: PrefixRouteRule? = null,
) {
    val prefixTag: String?
        get() = matchedRule?.tag

    val matchedRuleId: String?
        get() = matchedRule?.id
}

/**
 * Deterministic, zero-LLM voice-prefix command parser.
 *
 * Strips leading command prefixes case-insensitively (e.g. `"Task: add regression test"` ->
 * `cleanText = "add regression test"`, `prefixTag = "task"`), supporting both punctuated ASR
 * (`Parakeet TDT`, `Whisper`) and unpunctuated lowercase ASR (`Moonshine Tiny`).
 */
class PrefixCommandParser {

    fun parse(
        rawText: String,
        rules: List<PrefixRouteRule> = DEFAULT_RULES,
    ): PrefixParseResult {
        val trimmedRaw = rawText.trim()
        if (trimmedRaw.isEmpty()) {
            return PrefixParseResult(rawText = "", cleanText = "", matchedRule = null)
        }

        // Evaluate longer trigger phrases first so "Note to Obsidian" wins before "Note".
        val candidates = rules
            .filter { it.enabled }
            .mapNotNull { rule ->
                val normalizedTrigger = normalizeTrigger(rule.triggerPhrase)
                if (normalizedTrigger.isEmpty()) null else (rule to normalizedTrigger)
            }
            .sortedByDescending { (_, normalizedTrigger) -> normalizedTrigger.length }

        for ((rule, normalizedTrigger) in candidates) {
            val pattern = buildTriggerRegex(normalizedTrigger)
            val match = pattern.matchEntire(trimmedRaw) ?: continue
            val strippedBody = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (strippedBody.isNotEmpty()) {
                return PrefixParseResult(
                    rawText = trimmedRaw,
                    cleanText = strippedBody,
                    matchedRule = rule,
                )
            }
        }

        return PrefixParseResult(
            rawText = trimmedRaw,
            cleanText = trimmedRaw,
            matchedRule = null,
        )
    }

    private fun normalizeTrigger(triggerPhrase: String): String {
        return triggerPhrase
            .trim()
            .trimEnd(':', ',', '-', '\u2014', ';', '.')
            .trim()
    }

    private fun buildTriggerRegex(normalizedTrigger: String): Regex {
        // Allow flexible whitespace between words in multi-word triggers ("Note   to Obsidian")
        val tokens = normalizedTrigger.split(WHITESPACE_REGEX).filter { it.isNotEmpty() }
        val escapedPhrase = tokens.joinToString(separator = "\\s+") { Regex.escape(it) }
        // Require either explicit delimiter punctuation (:, -, - , ,) or whitespace before body
        return Regex(
            pattern = "^[\"'\u201C\u2018]*$escapedPhrase(?:\\s*[:,\\-\u2014;]+\\s*|\\s+)(.+)$",
            options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        val DEFAULT_RULES: List<PrefixRouteRule> = listOf(
            PrefixRouteRule(
                id = "rule_obsidian",
                tag = "obsidian",
                triggerPhrase = "Note to Obsidian",
                actionType = PrefixTargetAction.DEFAULT_ROUTES,
            ),
            PrefixRouteRule(
                id = "rule_task",
                tag = "task",
                triggerPhrase = "Task",
                actionType = PrefixTargetAction.DEFAULT_ROUTES,
            ),
            PrefixRouteRule(
                id = "rule_note",
                tag = "note",
                triggerPhrase = "Note",
                actionType = PrefixTargetAction.DEFAULT_ROUTES,
            ),
            PrefixRouteRule(
                id = "rule_webhook",
                tag = "webhook",
                triggerPhrase = "Webhook",
                actionType = PrefixTargetAction.DEFAULT_ROUTES,
            ),
        )

        fun decodeRulesOrDefault(serializedJson: String): List<PrefixRouteRule> {
            if (serializedJson.isBlank()) return DEFAULT_RULES
            return runCatching {
                json.decodeFromString<List<PrefixRouteRule>>(serializedJson)
            }.getOrDefault(DEFAULT_RULES)
        }

        fun encodeRules(rules: List<PrefixRouteRule>): String {
            return json.encodeToString(rules)
        }
    }
}
