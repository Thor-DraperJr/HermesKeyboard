package helium314.keyboard.latin.ai

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * On-device bidirectional voice style learner.
 *
 * Observes how Thor naturally writes, how he edits AI rewrites, and which AI rewrites he undoes.
 * Stores a bounded, sanitized JSON profile in app-private storage (`voice_style_profile.json`)
 * and periodically distills a compact voice summary for prompt injection.
 */
object VoiceStyleLearner {
    private const val TAG = "VoiceStyleLearner"
    private const val PROFILE_FILENAME = "voice_style_profile.json"
    private const val MAX_LEARNED_PROFILE_CHARS = 600
    private const val MAX_NATURAL_SAMPLES = 15
    private const val MAX_CORRECTIONS = 10
    private const val MAX_REJECTED_EDITS = 10
    private const val DISTILL_PENDING_THRESHOLD = 5
    private const val DISTILL_COOLDOWN_MS = 120_000L

    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}")
    private val URL_REGEX = Regex("https?://\\S+|www\\.\\S+", RegexOption.IGNORE_CASE)
    private val LONG_NUMBER_REGEX = Regex("\\d{6,}")
    private val PLACEHOLDER_REGEX = Regex("\\[(?:email|url|number)]")
    private val SECRET_PREFIX_REGEX = Regex(
        "(?:^|\\s)(?:ghu_|ghp_|gho_|ghs_|github_pat_|sk-[A-Za-z0-9]|xox[baprs]-|AIza[0-9A-Za-z_-]|Bearer\\s+[A-Za-z0-9._-]{16,})"
    )

    private val lock = Any()
    private val distilling = AtomicBoolean(false)

    // In-memory active AI edit session state for the current text field
    private var hasActiveAiEdit: Boolean = false
    private var lastAiBefore: String = ""
    private var lastAiAfter: String = ""

    private data class VoiceProfile(
        var learnedProfile: String = "",
        val naturalSamples: MutableList<String> = mutableListOf(),
        val corrections: MutableList<Pair<String, String>> = mutableListOf(),
        val rejectedEdits: MutableList<Pair<String, String>> = mutableListOf(),
        var pendingEvents: Int = 0,
        var lastDistilledAtMs: Long = 0L
    )

    private fun profileFile(context: Context): File = File(context.filesDir, PROFILE_FILENAME)

    private fun loadProfile(context: Context): VoiceProfile {
        val file = profileFile(context)
        if (!file.exists()) return VoiceProfile()
        return try {
            val json = JSONObject(file.readText(Charsets.UTF_8))
            val profile = VoiceProfile(
                learnedProfile = json.optString("learnedProfile", "").take(MAX_LEARNED_PROFILE_CHARS),
                pendingEvents = json.optInt("pendingEvents", 0),
                lastDistilledAtMs = json.optLong("lastDistilledAtMs", 0L)
            )
            val samplesArr = json.optJSONArray("naturalSamples")
            if (samplesArr != null) {
                for (i in 0 until samplesArr.length()) {
                    val s = samplesArr.optString(i, "")
                    if (s.isNotBlank()) profile.naturalSamples.add(s)
                }
            }
            val corrArr = json.optJSONArray("corrections")
            if (corrArr != null) {
                for (i in 0 until corrArr.length()) {
                    val obj = corrArr.optJSONObject(i) ?: continue
                    val ai = obj.optString("ai", "")
                    val user = obj.optString("user", "")
                    if (ai.isNotBlank() && user.isNotBlank()) {
                        profile.corrections.add(ai to user)
                    }
                }
            }
            val rejArr = json.optJSONArray("rejectedEdits")
            if (rejArr != null) {
                for (i in 0 until rejArr.length()) {
                    val obj = rejArr.optJSONObject(i) ?: continue
                    val before = obj.optString("before", "")
                    val ai = obj.optString("ai", "")
                    if (ai.isNotBlank()) {
                        profile.rejectedEdits.add(before to ai)
                    }
                }
            }
            trimBounds(profile)
            profile
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load voice profile", e)
            VoiceProfile()
        }
    }

    private fun saveProfile(context: Context, profile: VoiceProfile) {
        trimBounds(profile)
        try {
            val json = JSONObject().apply {
                put("learnedProfile", profile.learnedProfile.take(MAX_LEARNED_PROFILE_CHARS))
                put("pendingEvents", profile.pendingEvents)
                put("lastDistilledAtMs", profile.lastDistilledAtMs)
                put("naturalSamples", JSONArray().apply {
                    profile.naturalSamples.forEach { put(it) }
                })
                put("corrections", JSONArray().apply {
                    profile.corrections.forEach { (ai, user) ->
                        put(JSONObject().put("ai", ai).put("user", user))
                    }
                })
                put("rejectedEdits", JSONArray().apply {
                    profile.rejectedEdits.forEach { (before, ai) ->
                        put(JSONObject().put("before", before).put("ai", ai))
                    }
                })
            }
            val file = profileFile(context)
            file.parentFile?.mkdirs()
            file.writeText(json.toString(), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to save voice profile", e)
        }
    }

    private fun trimBounds(profile: VoiceProfile) {
        if (profile.learnedProfile.length > MAX_LEARNED_PROFILE_CHARS) {
            profile.learnedProfile = profile.learnedProfile.take(MAX_LEARNED_PROFILE_CHARS)
        }
        while (profile.naturalSamples.size > MAX_NATURAL_SAMPLES) {
            profile.naturalSamples.removeAt(0)
        }
        while (profile.corrections.size > MAX_CORRECTIONS) {
            profile.corrections.removeAt(0)
        }
        while (profile.rejectedEdits.size > MAX_REJECTED_EDITS) {
            profile.rejectedEdits.removeAt(0)
        }
    }

    const val AUTO_POLISH_PAUSE_INSTRUCTION =
        "Preserve incomplete sentences without inventing new words; only fix spelling, punctuation, capitalization, and natural phrasing of what is already written."

    const val DISTILL_META_PROMPT =
        "Summarize Thor's writing voice habits (tone, word choice, contractions, sentence rhythm, and style preferences) in <= 500 characters based on these samples, corrections, and undos. Raw mobile drafts naturally contain typos, missing apostrophes, uncapitalized words, and accidental periods — ignore all mechanical typing errors and NEVER instruct preserving typos, misspellings, missing apostrophes, missing capitalization, or broken punctuation. Always allow spelling, punctuation, and capitalization fixes. Return only the summary text, nothing else."

    const val VOICE_CONTEXT_GUARDRAIL =
        "Apply this voice profile to tone, word choice, and contractions only. Always fix spelling, typos, missing apostrophes, wrong words, capitalization, and broken punctuation (such as accidental mid-sentence periods) — never preserve typos."

    /**
     * Decide whether pressing the keyboard Send key should run auto-polish before sending.
     */
    private val CHAT_OR_SOCIAL_PACKAGES = setOf(
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.discord",
        "com.twitter.android",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.microsoft.teams",
        "com.Slack",
        "org.telegram.messenger",
        "org.thoughtcrime.securesms",
        "com.facebook.orca",
        "com.instagram.android",
        "com.linkedin.android",
        "com.reddit.frontpage"
    )

    @JvmStatic
    fun isChatOrSocialApp(packageName: String?): Boolean {
        val pkg = packageName?.trim() ?: return false
        return pkg in CHAT_OR_SOCIAL_PACKAGES
    }

    @JvmStatic
    fun shouldAutoPolishOnSend(
        text: String,
        lastPolishedText: String?,
        enabled: Boolean,
        isPassword: Boolean,
        isIncognito: Boolean
    ): Boolean {
        if (!enabled || isPassword || isIncognito) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 2000) return false
        if (trimmed.startsWith("/")) return false
        val lower = trimmed.lowercase()
        if ((lower.startsWith("http://") || lower.startsWith("https://")) && !trimmed.any { it.isWhitespace() }) {
            return false
        }
        val wordCount = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
        if (wordCount < 2 && trimmed.length < 12) return false
        if (lastPolishedText != null && trimmed == lastPolishedText.trim()) return false
        return true
    }

    /**
     * Decide whether a brief typing pause should trigger silent background auto-polish.
     */
    @JvmStatic
    fun shouldAutoPolishOnPause(
        text: String,
        lastPolishedText: String?,
        enabled: Boolean,
        isPassword: Boolean,
        isIncognito: Boolean,
        isNonProseField: Boolean
    ): Boolean {
        if (!enabled || isPassword || isIncognito || isNonProseField) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 1500) return false
        if (trimmed.startsWith("/")) return false
        val lower = trimmed.lowercase()
        if ((lower.startsWith("http://") || lower.startsWith("https://")) && !trimmed.any { it.isWhitespace() }) {
            return false
        }
        val wordCount = trimmed.split(Regex("\\s+")).count { it.isNotEmpty() }
        if (wordCount < 2 && trimmed.length < 12) return false
        if (lastPolishedText != null && trimmed == lastPolishedText.trim()) return false
        return true
    }

    /**
     * Decide whether an explicit Polish & Send tap (Hermes head in a chat/social app) should
     * run AI polish before sending. Allows short prose (e.g. "omw") while skipping slash
     * commands, bare URLs, over-length drafts, and already-polished text.
     */
    @JvmStatic
    fun shouldPolishOnExplicitSend(
        text: String,
        lastPolishedText: String?
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length > 2000) return false
        if (trimmed.startsWith("/")) return false
        val lower = trimmed.lowercase()
        if ((lower.startsWith("http://") || lower.startsWith("https://")) && !trimmed.any { it.isWhitespace() }) {
            return false
        }
        if (lastPolishedText != null && trimmed == lastPolishedText.trim()) return false
        return true
    }

    /**
     * Validate an AI polish result before replacing field text. Rejects null/blank strings and
     * bracketed error/cancel sentinels returned by AiServiceSync (e.g. "[Cancelled]", "[Copilot: ...]").
     */
    @JvmStatic
    fun isUsablePolishResult(result: String?): Boolean {
        val trimmed = result?.trim() ?: return false
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) return false
        return true
    }

    /**
     * Format a rejected AI result (null/blank or bracketed AiServiceSync error sentinel)
     * into a concise banner message for showAiBriefMessage instead of overwriting field text.
     */
    @JvmStatic
    fun aiErrorBannerMessage(result: String?): String {
        val trimmed = result?.trim().orEmpty()
        if (trimmed.isEmpty()) return "AI returned an empty result"
        if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
            return trimmed.substring(1, trimmed.length - 1).trim().ifEmpty { "AI request failed" }
        }
        return trimmed
    }

    /**
     * Sanitize and validate a text sample for safe on-device voice learning.
     *
     * Rejects text shorter than 15 or longer than 400 chars, secret/token/OTP-like strings,
     * and strings that are mostly digits or symbols. Redacts emails, URLs, and 6+ digit numbers.
     */
    @JvmStatic
    fun sanitizeSample(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.length < 15 || trimmed.length > 400) return null
        if (SECRET_PREFIX_REGEX.containsMatchIn(trimmed)) return null

        // Single unbroken token of 20+ chars (likely a password, token, hash, or bare URL)
        if (!trimmed.any { it.isWhitespace() } && trimmed.length >= 20) return null

        var sanitized = EMAIL_REGEX.replace(trimmed, "[email]")
        sanitized = URL_REGEX.replace(sanitized, "[url]")
        sanitized = LONG_NUMBER_REGEX.replace(sanitized, "[number]")
        sanitized = sanitized.trim()

        // Strip redaction placeholders before checking letter ratio
        val withoutPlaceholders = PLACEHOLDER_REGEX.replace(sanitized, "")
        val nonWs = withoutPlaceholders.count { !it.isWhitespace() }
        val letters = withoutPlaceholders.count { it.isLetter() }
        if (nonWs == 0 || letters < 8 || letters * 2 < nonWs) return null

        return sanitized
    }

    @JvmStatic
    fun recordNaturalSample(
        context: Context,
        text: String,
        isIncognito: Boolean,
        isPassword: Boolean
    ) {
        if (isIncognito || isPassword) return
        val sanitized = sanitizeSample(text) ?: return
        synchronized(lock) {
            val profile = loadProfile(context)
            if (profile.naturalSamples.lastOrNull() == sanitized) return
            profile.naturalSamples.remove(sanitized)
            profile.naturalSamples.add(sanitized)
            profile.pendingEvents += 1
            saveProfile(context, profile)
        }
    }

    private fun areRelatedTexts(a: String, b: String): Boolean {
        val wordsA = a.lowercase().split(Regex("[^a-z0-9']+")).filter { it.length >= 2 }.toSet()
        val wordsB = b.lowercase().split(Regex("[^a-z0-9']+")).filter { it.length >= 2 }.toSet()
        if (wordsA.isEmpty() || wordsB.isEmpty()) return false
        val overlap = wordsA.intersect(wordsB).size
        val minSize = minOf(wordsA.size, wordsB.size)
        return overlap.toDouble() / minSize.toDouble() >= 0.25
    }

    @JvmStatic
    fun clearActiveAiEdit() {
        synchronized(lock) {
            hasActiveAiEdit = false
            lastAiBefore = ""
            lastAiAfter = ""
        }
    }

    @JvmStatic
    fun recordAiEditStarted(rawBefore: String, aiAfter: String) {
        val trimmedAfter = aiAfter.trim()
        if (trimmedAfter.isEmpty()) return
        synchronized(lock) {
            hasActiveAiEdit = true
            lastAiBefore = rawBefore.trim()
            lastAiAfter = trimmedAfter
        }
    }

    @JvmStatic
    fun recordAiUndo(
        context: Context,
        aiModel: String?,
        prefs: SharedPreferences?
    ) {
        val recorded: Boolean
        synchronized(lock) {
            if (!hasActiveAiEdit) return
            val before = lastAiBefore
            val after = lastAiAfter
            hasActiveAiEdit = false
            lastAiBefore = ""
            lastAiAfter = ""

            val cleanAfter = sanitizeSample(after)
            val cleanBefore = if (before.isBlank()) "" else sanitizeSample(before)
            if (cleanAfter == null || (before.isNotBlank() && cleanBefore == null)) {
                recorded = false
            } else {
                val profile = loadProfile(context)
                profile.rejectedEdits.add((cleanBefore ?: "") to cleanAfter)
                profile.pendingEvents += 1
                saveProfile(context, profile)
                recorded = true
            }
        }
        if (recorded) {
            maybeDistillProfileAsync(context, aiModel, prefs, force = true)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun recordFieldFinalized(
        context: Context,
        finalText: String,
        isIncognito: Boolean,
        isPassword: Boolean,
        aiModel: String? = null,
        prefs: SharedPreferences? = null
    ) {
        if (isIncognito || isPassword) {
            synchronized(lock) {
                hasActiveAiEdit = false
                lastAiBefore = ""
                lastAiAfter = ""
            }
            return
        }

        var shouldDistill = false
        var forceDistill = false

        synchronized(lock) {
            if (hasActiveAiEdit) {
                val before = lastAiBefore
                val after = lastAiAfter
                hasActiveAiEdit = false
                lastAiBefore = ""
                lastAiAfter = ""

                val trimmedFinal = finalText.trim()
                if (trimmedFinal.isNotEmpty() && trimmedFinal != after) {
                    val cleanAfter = sanitizeSample(after)
                    val cleanFinal = sanitizeSample(trimmedFinal)
                    if (cleanAfter != null && cleanFinal != null && cleanFinal != cleanAfter) {
                        val profile = loadProfile(context)
                        if (areRelatedTexts(cleanAfter, cleanFinal)) {
                            profile.corrections.add(cleanAfter to cleanFinal)
                            profile.pendingEvents += 1
                            saveProfile(context, profile)
                            shouldDistill = true
                            forceDistill = true
                        } else {
                            if (profile.naturalSamples.lastOrNull() != cleanFinal) {
                                profile.naturalSamples.remove(cleanFinal)
                                profile.naturalSamples.add(cleanFinal)
                                profile.pendingEvents += 1
                                saveProfile(context, profile)
                            }
                            if (profile.pendingEvents >= DISTILL_PENDING_THRESHOLD) {
                                shouldDistill = true
                            }
                        }
                    }
                } else if (before.isNotBlank()) {
                    val cleanBefore = sanitizeSample(before)
                    if (cleanBefore != null) {
                        val profile = loadProfile(context)
                        if (profile.naturalSamples.lastOrNull() != cleanBefore) {
                            profile.naturalSamples.remove(cleanBefore)
                            profile.naturalSamples.add(cleanBefore)
                            profile.pendingEvents += 1
                            saveProfile(context, profile)
                        }
                        if (profile.pendingEvents >= DISTILL_PENDING_THRESHOLD) {
                            shouldDistill = true
                        }
                    }
                }
            } else {
                val sanitized = sanitizeSample(finalText)
                if (sanitized != null) {
                    val profile = loadProfile(context)
                    if (profile.naturalSamples.lastOrNull() != sanitized) {
                        profile.naturalSamples.remove(sanitized)
                        profile.naturalSamples.add(sanitized)
                        profile.pendingEvents += 1
                        saveProfile(context, profile)
                    }
                    if (profile.pendingEvents >= DISTILL_PENDING_THRESHOLD) {
                        shouldDistill = true
                    }
                }
            }
        }

        if (shouldDistill) {
            maybeDistillProfileAsync(context, aiModel, prefs, force = forceDistill)
        }
    }

    @JvmStatic
    fun buildVoiceContext(context: Context): String {
        val profile = synchronized(lock) { loadProfile(context) }
        if (profile.learnedProfile.isBlank() &&
            profile.naturalSamples.isEmpty() &&
            profile.corrections.isEmpty() &&
            profile.rejectedEdits.isEmpty()
        ) {
            return ""
        }

        val sb = StringBuilder()
        sb.append("Learned voice profile for Thor:")
        sb.append("\n").append(VOICE_CONTEXT_GUARDRAIL)
        if (profile.learnedProfile.isNotBlank()) {
            sb.append("\n").append(profile.learnedProfile.trim())
        }
        if (profile.naturalSamples.isNotEmpty()) {
            sb.append("\nRecent raw mobile drafts (tone/vocabulary reference only; ignore typos and missing punctuation):")
            for (sample in profile.naturalSamples.takeLast(5)) {
                sb.append("\n- ").append(sample)
            }
        }
        if (profile.corrections.isNotEmpty()) {
            sb.append("\nThor edited your rewrite to this — match his preference:")
            for ((ai, user) in profile.corrections.takeLast(3)) {
                sb.append("\n- AI: \"").append(ai).append("\" -> Thor: \"").append(user).append("\"")
            }
        }
        if (profile.rejectedEdits.isNotEmpty()) {
            sb.append("\nThor undid this rewrite — stay closer to his original:")
            for ((before, ai) in profile.rejectedEdits.takeLast(2)) {
                if (before.isNotBlank()) {
                    sb.append("\n- Original: \"").append(before).append("\" -> Undone AI: \"").append(ai).append("\"")
                } else {
                    sb.append("\n- Undone AI: \"").append(ai).append("\"")
                }
            }
        }
        return sb.toString().trim()
    }

    @JvmStatic
    @JvmOverloads
    fun maybeDistillProfileAsync(
        context: Context,
        aiModel: String?,
        prefs: SharedPreferences?,
        force: Boolean = false
    ) {
        if (aiModel.isNullOrBlank() || prefs == null) return
        val appContext = context.applicationContext ?: context

        val snapshot: VoiceProfile
        synchronized(lock) {
            val profile = loadProfile(appContext)
            val now = System.currentTimeMillis()
            if (now - profile.lastDistilledAtMs < DISTILL_COOLDOWN_MS) return
            if (!force && profile.pendingEvents < DISTILL_PENDING_THRESHOLD) return
            if (profile.naturalSamples.isEmpty() && profile.corrections.isEmpty() && profile.rejectedEdits.isEmpty()) {
                return
            }
            snapshot = VoiceProfile(
                learnedProfile = profile.learnedProfile,
                naturalSamples = profile.naturalSamples.toMutableList(),
                corrections = profile.corrections.toMutableList(),
                rejectedEdits = profile.rejectedEdits.toMutableList(),
                pendingEvents = profile.pendingEvents,
                lastDistilledAtMs = profile.lastDistilledAtMs
            )
        }

        if (!distilling.compareAndSet(false, true)) return

        Thread({
            try {
                val inputBuilder = StringBuilder()
                if (snapshot.learnedProfile.isNotBlank()) {
                    inputBuilder.append("Current profile:\n").append(snapshot.learnedProfile).append("\n\n")
                }
                if (snapshot.naturalSamples.isNotEmpty()) {
                    inputBuilder.append("Natural samples:\n")
                    snapshot.naturalSamples.forEach { inputBuilder.append("- ").append(it).append("\n") }
                    inputBuilder.append("\n")
                }
                if (snapshot.corrections.isNotEmpty()) {
                    inputBuilder.append("User corrections to AI rewrites:\n")
                    snapshot.corrections.forEach { (ai, user) ->
                        inputBuilder.append("- AI: \"").append(ai).append("\" -> User: \"").append(user).append("\"\n")
                    }
                    inputBuilder.append("\n")
                }
                if (snapshot.rejectedEdits.isNotEmpty()) {
                    inputBuilder.append("AI rewrites the user undid:\n")
                    snapshot.rejectedEdits.forEach { (before, ai) ->
                        inputBuilder.append("- Original: \"").append(before).append("\" -> Undone: \"").append(ai).append("\"\n")
                    }
                }

                val result = AiServiceSync.processWithModelAndInstruction(
                    text = inputBuilder.toString().trim(),
                    aiModel = aiModel,
                    instruction = DISTILL_META_PROMPT,
                    prefs = prefs,
                    cancelHandle = null,
                    includeVoiceContext = false
                ).trim()

                if (isUsablePolishResult(result)) {
                    synchronized(lock) {
                        val latest = loadProfile(appContext)
                        latest.learnedProfile = result.take(MAX_LEARNED_PROFILE_CHARS)
                        latest.pendingEvents = 0
                        latest.lastDistilledAtMs = System.currentTimeMillis()
                        saveProfile(appContext, latest)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Background voice distillation failed", e)
            } finally {
                distilling.set(false)
            }
        }, "VoiceStyleDistill").apply {
            isDaemon = true
            start()
        }
    }

    @JvmStatic
    fun clear(context: Context) {
        synchronized(lock) {
            hasActiveAiEdit = false
            lastAiBefore = ""
            lastAiAfter = ""
            try {
                val file = profileFile(context)
                if (file.exists()) file.delete()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to clear voice profile", e)
            }
        }
    }
}
