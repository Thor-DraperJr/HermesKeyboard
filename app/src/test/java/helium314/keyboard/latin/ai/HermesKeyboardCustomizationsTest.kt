package helium314.keyboard.latin.ai

import helium314.keyboard.latin.ai.tools.AiToolCatalog
import helium314.keyboard.latin.ai.tools.GitHubTool
import helium314.keyboard.latin.ai.tools.ToolContext
import helium314.keyboard.latin.ai.tools.ToolGate
import helium314.keyboard.latin.common.Constants.Separators
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.ToolbarKey
import helium314.keyboard.latin.utils.defaultPinnedToolbarPref
import org.json.JSONArray
import org.json.JSONObject
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class HermesKeyboardCustomizationsTest {

    @Test
    fun `GitHubTool is registered in AiToolCatalog and gated on network`() {
        val tool = AiToolCatalog.byName("github_api")
        assertNotNull(tool, "github_api tool must be registered in AiToolCatalog")
        assertEquals(ToolGate.NETWORK, tool.gate)
        val enabledWithNetwork = AiToolCatalog.enabled(allowNetwork = true, allowActions = false)
        assertTrue(enabledWithNetwork.any { it.name == "github_api" })
        val disabledWithoutNetwork = AiToolCatalog.enabled(allowNetwork = false, allowActions = true)
        assertFalse(disabledWithoutNetwork.any { it.name == "github_api" })
    }

    @Test
    fun `GitHubTool validates required arguments cleanly without throwing`() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("test_prefs", 0)
        val tool = GitHubTool()
        val ctx = ToolContext(context, null, prefs)

        val missingRepo = tool.execute(JSONObject().put("action", "list_issues"), ctx)
        assertTrue(missingRepo.isError)
        assertTrue(missingRepo.content.contains("owner/repo"))

        val unknownAction = tool.execute(JSONObject().put("action", "invalid_op"), ctx)
        assertTrue(unknownAction.isError)
        assertTrue(unknownAction.content.contains("Unknown action"))
    }

    @Test
    fun `Defaults encode Thor natural voice with contractions while keeping STE alias and chip`() {
        assertTrue(Defaults.PREF_AI_ALLOW_NETWORK_TOOLS)
        assertTrue(Defaults.PREF_AI_INSTRUCTION.contains("contractions"))
        assertTrue(Defaults.PREF_AI_INSTRUCTION.contains("don't"))
        assertTrue(Defaults.PREF_AI_INSTRUCTION.contains("punctuation"))
        assertTrue(Defaults.PREF_AI_INSTRUCTION.contains("capitalization"))
        assertTrue(Defaults.PREF_AI_INSTRUCTION.contains("spelling"))
        assertFalse(Defaults.PREF_AI_INSTRUCTION.contains("ASD-STE100"))
        assertTrue(Defaults.PREF_AI_LOREBOOK.contains("Thor Draper Jr."))
        assertTrue(Defaults.PREF_AI_LOREBOOK.contains("natural contractions"))

        val aliases = JSONArray(Defaults.PREF_AI_PROMPT_ALIASES)
        val names = (0 until aliases.length()).map { aliases.getJSONObject(it).getString("name") }
        assertTrue("reply" in names)
        assertTrue("ste" in names)

        val chips = JSONArray(Defaults.PREF_AI_TONE_CHIPS)
        val chipNames = (0 until chips.length()).map { chips.getJSONObject(it).getString("name") }
        assertTrue("Thor STE" in chipNames)
        assertTrue("Direct Reply" in chipNames)
        assertEquals("", SecureApiKeys.getKey(Settings.PREF_GITHUB_API_KEY))
        assertEquals("", SecureApiKeys.getKey(Settings.PREF_COPILOT_API_KEY))
        assertEquals("copilot:claude-haiku-5.5", Defaults.PREF_AI_MODEL)
        assertTrue(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:claude-haiku-5.5" })
        assertTrue(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:gemini-4-hydrogen" })
        assertTrue(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:gemini-4-carbon" })
        assertTrue(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:gemini-4-neon" })
        assertFalse(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:gemini-3.8-flash" })
        assertFalse(AiServiceSync.CLOUD_MODELS.any { it.second == "copilot:gemini-4-argon" })
        assertEquals("low", AiServiceSync.fastCopilotReasoningEffort("https://api.githubcopilot.com/chat/completions", "gemini-4-hydrogen"))
        assertEquals("low", AiServiceSync.fastCopilotReasoningEffort("https://api.githubcopilot.com/chat/completions", "gemini-4-neon"))
        assertEquals(null, AiServiceSync.fastCopilotReasoningEffort("https://api.githubcopilot.com/chat/completions", "claude-haiku-5.5"))
        assertEquals("copilot:claude-haiku-5.5", AiServiceSync.normalizeModelId("copilot:gemini-3.8-flash"))
        assertEquals("copilot:gemini-4-neon", AiServiceSync.normalizeModelId("copilot:gemini-4-argon"))
        assertEquals("copilot:claude-haiku-5.5", AiServiceSync.normalizeModelId("  copilot:claude-haiku-5.5  "))
        assertTrue(AiServiceSync.isVisionCapable("copilot:gemini-3.8-flash"))
        assertTrue(AiServiceSync.isVisionCapable("copilot:gemini-4-argon"))
    }

    @Test
    fun `VoiceStyleLearner sanitizeSample redacts PII and rejects short or secret text`() {
        assertEquals(null, VoiceStyleLearner.sanitizeSample("too short"))
        assertEquals(null, VoiceStyleLearner.sanitizeSample("12345678901234567890"))
        assertEquals(null, VoiceStyleLearner.sanitizeSample("ghp_1234567890abcdef1234567890"))

        val sanitized = VoiceStyleLearner.sanitizeSample(
            "Email me at thor@example.com or check https://docs.thordraperjr.com/rules ref 1234567"
        )
        assertNotNull(sanitized)
        assertFalse(sanitized.contains("thor@example.com"))
        assertFalse(sanitized.contains("https://docs.thordraperjr.com"))
        assertFalse(sanitized.contains("1234567"))
        assertTrue(sanitized.contains("[email]"))
        assertTrue(sanitized.contains("[url]"))
        assertTrue(sanitized.contains("[number]"))
    }

    @Test
    fun `VoiceStyleLearner persists natural samples, undos, and manual corrections to profile JSON`() {
        val context = RuntimeEnvironment.getApplication()
        VoiceStyleLearner.clear(context)
        try {
            assertEquals("", VoiceStyleLearner.buildVoiceContext(context))

            VoiceStyleLearner.recordNaturalSample(
                context,
                "I'm heading out now, I'll text you when I'm close.",
                isIncognito = false,
                isPassword = false
            )

            VoiceStyleLearner.recordAiEditStarted(
                "cant make it tonight sorry",
                "I cannot attend this evening. My apologies."
            )
            VoiceStyleLearner.recordAiUndo(context, null, null)

            VoiceStyleLearner.recordAiEditStarted(
                "doesnt look right to me",
                "It does not appear correct to me."
            )
            VoiceStyleLearner.recordFieldFinalized(
                context,
                "It doesn't look right to me.",
                isIncognito = false,
                isPassword = false,
                aiModel = null,
                prefs = null
            )

            val profileFile = java.io.File(context.filesDir, "voice_style_profile.json")
            assertTrue(profileFile.exists(), "voice_style_profile.json should be persisted")

            val voiceContext = VoiceStyleLearner.buildVoiceContext(context)
            assertTrue(voiceContext.contains(VoiceStyleLearner.VOICE_CONTEXT_GUARDRAIL))
            assertTrue(voiceContext.contains("I'm heading out now, I'll text you when I'm close."))
            assertTrue(voiceContext.contains("It doesn't look right to me."))
            assertTrue(voiceContext.contains("I cannot attend this evening. My apologies."))
            assertTrue(VoiceStyleLearner.DISTILL_META_PROMPT.contains("NEVER instruct preserving typos"))
        } finally {
            VoiceStyleLearner.clear(context)
        }
    }

    @Test
    fun `VoiceStyleLearner blocks recording in password or incognito fields`() {
        val context = RuntimeEnvironment.getApplication()
        VoiceStyleLearner.clear(context)
        try {
            VoiceStyleLearner.recordNaturalSample(
                context,
                "This is a private incognito message that shouldn't be saved.",
                isIncognito = true,
                isPassword = false
            )
            VoiceStyleLearner.recordNaturalSample(
                context,
                "My secret passphrase for the vault is stored nowhere.",
                isIncognito = false,
                isPassword = true
            )
            VoiceStyleLearner.recordFieldFinalized(
                context,
                "Another private text that must not be recorded at all.",
                isIncognito = true,
                isPassword = false
            )
            VoiceStyleLearner.recordFieldFinalized(
                context,
                "Password field content must never be learned or saved.",
                isIncognito = false,
                isPassword = true
            )

            assertEquals("", VoiceStyleLearner.buildVoiceContext(context))
            val profileFile = java.io.File(context.filesDir, "voice_style_profile.json")
            assertFalse(profileFile.exists())
        } finally {
            VoiceStyleLearner.clear(context)
        }
    }

    @Test
    fun `defaultPinnedToolbarPref pins only AI_ASSIST`() {
        val pinned = defaultPinnedToolbarPref.split(Separators.ENTRY).mapNotNull { entry ->
            val parts = entry.split(Separators.KV)
            if (parts.size == 2 && parts[1] == "true") ToolbarKey.valueOf(parts[0]) else null
        }.toSet()

        assertEquals(setOf(ToolbarKey.AI_ASSIST), pinned)
        assertFalse(ToolbarKey.AI_CONVERSATION in pinned)
        assertFalse(ToolbarKey.AI_SLOT_1 in pinned)
        assertFalse(ToolbarKey.AI_SLOT_2 in pinned)
        assertFalse(ToolbarKey.AI_CLIPBOARD in pinned)
        assertFalse(ToolbarKey.AI_TONE in pinned)
        assertFalse(ToolbarKey.AI_VOICE in pinned)
    }

    @Test
    fun `PREF_AI_AUTO_POLISH_ON_SEND defaults to true and shouldAutoPolishOnSend filters appropriately`() {
        assertTrue(Defaults.PREF_AI_AUTO_POLISH_ON_SEND)
        assertEquals("ai_auto_polish_on_send", Settings.PREF_AI_AUTO_POLISH_ON_SEND)

        assertTrue(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
        assertTrue(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "acknowledgment",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = false,
                isPassword = false,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = true,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = true
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "ok",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "/help",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "https://docs.thordraperjr.com/global-rules/",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnSend(
                text = "On my way home now, want to grab dinner?",
                lastPolishedText = "On my way home now, want to grab dinner?",
                enabled = true,
                isPassword = false,
                isIncognito = false
            )
        )
    }

    @Test
    fun `PREF_AI_AUTO_POLISH_ON_PAUSE defaults to true and shouldAutoPolishOnPause filters appropriately`() {
        assertTrue(Defaults.PREF_AI_AUTO_POLISH_ON_PAUSE)
        assertEquals("ai_auto_polish_on_pause", Settings.PREF_AI_AUTO_POLISH_ON_PAUSE)
        assertTrue(VoiceStyleLearner.AUTO_POLISH_PAUSE_INSTRUCTION.contains("Preserve incomplete sentences"))

        assertTrue(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertTrue(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "acknowledgment",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = true
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = false,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = true,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "omw home now grab dinner?",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = true,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "/help",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "https://docs.thordraperjr.com/global-rules/",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "ok",
                lastPolishedText = null,
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
        assertFalse(
            VoiceStyleLearner.shouldAutoPolishOnPause(
                text = "On my way home now, want to grab dinner?",
                lastPolishedText = "On my way home now, want to grab dinner?",
                enabled = true,
                isPassword = false,
                isIncognito = false,
                isNonProseField = false
            )
        )
    }

    @Test
    fun `HermesScreenContextService matches Send and Post labels safely and identifies chat apps`() {
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Send"))
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Send SMS"))
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Send RCS"))
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Send message"))
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Post"))
        assertTrue(HermesScreenContextService.isSendOrPostLabel("Reply"))

        assertFalse(HermesScreenContextService.isSendOrPostLabel("Send voice message"))
        assertFalse(HermesScreenContextService.isSendOrPostLabel("Send attachment"))
        assertFalse(HermesScreenContextService.isSendOrPostLabel("Send location"))
        assertFalse(HermesScreenContextService.isSendOrPostLabel("Repost"))
        assertFalse(HermesScreenContextService.isSendOrPostLabel("Create post"))
        assertFalse(HermesScreenContextService.isSendOrPostLabel(""))
        assertFalse(HermesScreenContextService.isSendOrPostLabel(null))

        assertTrue(VoiceStyleLearner.isChatOrSocialApp("com.google.android.apps.messaging"))
        assertTrue(VoiceStyleLearner.isChatOrSocialApp("com.discord"))
        assertTrue(VoiceStyleLearner.isChatOrSocialApp("com.twitter.android"))
        assertFalse(VoiceStyleLearner.isChatOrSocialApp("com.android.chrome"))
    }

    @Test
    fun `isSendDispatchHandled prevents duplicate AI polish after IME_ACTION_SEND fallback`() {
        assertTrue(helium314.keyboard.latin.inputlogic.InputLogic.isSendDispatchHandled(true, false))
        assertTrue(helium314.keyboard.latin.inputlogic.InputLogic.isSendDispatchHandled(true, true))
        assertTrue(helium314.keyboard.latin.inputlogic.InputLogic.isSendDispatchHandled(false, true))
        assertFalse(helium314.keyboard.latin.inputlogic.InputLogic.isSendDispatchHandled(false, false))
    }

    @Test
    fun `isUsablePolishResult rejects AiServiceSync error sentinels and blank results`() {
        assertTrue(VoiceStyleLearner.isUsablePolishResult("On my way home now."))
        assertTrue(VoiceStyleLearner.isUsablePolishResult("See you at [home] soon"))
        assertFalse(VoiceStyleLearner.isUsablePolishResult(null))
        assertFalse(VoiceStyleLearner.isUsablePolishResult(""))
        assertFalse(VoiceStyleLearner.isUsablePolishResult("   "))
        assertFalse(VoiceStyleLearner.isUsablePolishResult("[Cancelled]"))
        assertFalse(VoiceStyleLearner.isUsablePolishResult("[Copilot: quota exceeded — try again later or check billing]"))
        assertFalse(VoiceStyleLearner.isUsablePolishResult("[Invalid model: copilot:bad]"))
    }

    @Test
    fun `shouldPolishOnExplicitSend skips slash commands, bare URLs, and already-polished drafts`() {
        assertTrue(VoiceStyleLearner.shouldPolishOnExplicitSend("omw", null))
        assertTrue(VoiceStyleLearner.shouldPolishOnExplicitSend("cant make it tonight", null))
        assertTrue(VoiceStyleLearner.shouldPolishOnExplicitSend("check https://docs.thordraperjr.com later", null))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("", null))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("/help", null))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("https://docs.thordraperjr.com/global-rules/", null))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("HTTP://example.com/test", null))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("On my way.", "On my way."))
        assertFalse(VoiceStyleLearner.shouldPolishOnExplicitSend("a".repeat(2001), null))
    }

    @Test
    fun `aiErrorBannerMessage strips sentinel brackets and handles blank results`() {
        assertEquals(
            "Copilot: quota exceeded",
            VoiceStyleLearner.aiErrorBannerMessage("[Copilot: quota exceeded]")
        )
        assertEquals(
            "Cancelled",
            VoiceStyleLearner.aiErrorBannerMessage("  [Cancelled]  ")
        )
        assertEquals(
            "AI returned an empty result",
            VoiceStyleLearner.aiErrorBannerMessage(null)
        )
        assertEquals(
            "AI returned an empty result",
            VoiceStyleLearner.aiErrorBannerMessage("   ")
        )
        assertEquals(
            "AI request failed",
            VoiceStyleLearner.aiErrorBannerMessage("[   ]")
        )
    }
}
