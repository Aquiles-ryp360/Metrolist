/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import com.metrolist.shared.api.lyrics.AiProviderPresets
import com.metrolist.shared.api.stems.DjStemServer
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.playback.DJ_VOICE_ALONE_STYLE
import com.metrolist.shared.playback.DjDiagnostics
import com.metrolist.shared.playback.DjMixMode
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.mp.KoinPlatform
import kotlin.math.roundToInt

/**
 * The AI DJ lives in its own settings page so the player page stays focused on plain playback. Three sections:
 * mixing (the DSP "hands"), the AI brain that directs them, and the optional spoken announcer.
 */
@Composable
internal fun SettingsUiRegistryBuilder.registerDjSettings(host: SharedSettingsHost) {
    val settings = Settings.shared
    page(
        id = SettingsPageId.DJ,
        title = stringResource(Res.string.dj_settings_title),
        subtitle = stringResource(Res.string.dj_settings_overview),
        icon = MetrolistIcons.Outlined.Headphones,
        tone = SettingsTone.PURPLE,
    ) {
        group("djMixing", stringResource(Res.string.dj_section_mixing)) {
            switch(
                id = "djModeEnabled",
                title = stringResource(Res.string.dj_mode),
                description = stringResource(Res.string.dj_mode_desc),
                checked = settings.djModeEnabled,
            ) {
                settings.djModeEnabled = it
                host.onSettingChanged(SettingsChangeEffect.AUDIO, null)
            }
            inlineSlider(
                id = "djBlendDuration",
                title = stringResource(Res.string.dj_blend_duration),
                valueLabel =
                    pluralStringResource(
                        Res.plurals.seconds,
                        settings.djBlendDuration.roundToInt(),
                        settings.djBlendDuration.roundToInt(),
                    ),
                value = settings.djBlendDuration,
                defaultValue = settings.defaultValue(settings::djBlendDuration),
                range = 4f..15f,
                steps = 10,
                description = stringResource(Res.string.dj_blend_duration_desc),
                enabled = settings.djModeEnabled,
            ) {
                settings.djBlendDuration = it.roundToInt().toFloat()
                host.onSettingChanged(SettingsChangeEffect.AUDIO, null)
            }
            switch(
                id = "djSurpriseMixes",
                title = stringResource(Res.string.dj_surprise_mixes),
                description = stringResource(Res.string.dj_surprise_mixes_desc),
                checked = settings.djSurpriseMixesEnabled,
                enabled = settings.djModeEnabled,
            ) {
                settings.djSurpriseMixesEnabled = it
            }
            // Diagnostics only have somewhere to go in the debug build, which is also the only one with options for testing.
            if (DjDiagnostics.sink != null) {
                switch(
                    id = "djTestMode",
                    title = stringResource(Res.string.dj_test_mode),
                    description = stringResource(Res.string.dj_test_mode_desc),
                    checked = settings.djTestModeEnabled,
                    enabled = settings.djModeEnabled,
                ) {
                    settings.djTestModeEnabled = it
                    host.onSettingChanged(SettingsChangeEffect.AUDIO, null)
                }
                val styles =
                    listOf(
                        SettingsChoice("", stringResource(Res.string.automatic)),
                        SettingsChoice(DjMixMode.BLEND.id, stringResource(Res.string.dj_mix_style_blend)),
                        SettingsChoice(DjMixMode.DROP.id, stringResource(Res.string.dj_mix_style_drop)),
                        SettingsChoice(DjMixMode.MASHUP.id, stringResource(Res.string.dj_mix_style_mashup)),
                        SettingsChoice(DjMixMode.ACAPELLA.id, stringResource(Res.string.dj_mix_style_acapella)),
                        SettingsChoice(DJ_VOICE_ALONE_STYLE, stringResource(Res.string.dj_mix_style_voice_alone)),
                    )
                choice(
                    id = "djMixStyle",
                    title = stringResource(Res.string.dj_mix_style),
                    description = stringResource(Res.string.dj_mix_style_desc),
                    valueLabel = styles.firstOrNull { it.id == settings.djMixStyle }?.label,
                    choices = styles,
                    selectedChoiceId = settings.djMixStyle,
                    enabled = settings.djModeEnabled,
                ) {
                    settings.djMixStyle = it
                }
            }
        }
        if (KoinPlatform.getKoin().getOrNull<DjStemServer>() != null) {
            group("djStems", stringResource(Res.string.dj_section_stems), footer = stringResource(Res.string.dj_stems_footer)) {
                switch(
                    id = "djStemsEnabled",
                    title = stringResource(Res.string.dj_stems),
                    description = stringResource(Res.string.dj_stems_desc),
                    checked = settings.djStemsEnabled,
                    enabled = settings.djModeEnabled,
                ) { enabled ->
                    settings.djStemsEnabled = enabled
                    // A server on the internet works without it, so the answer does not decide the switch.
                    if (enabled) host.onRequestLocalNetworkAccess?.invoke {}
                }
                val stemsOn = settings.djModeEnabled && settings.djStemsEnabled
                text(
                    id = "djStemsServerUrl",
                    title = stringResource(Res.string.dj_stems_server),
                    description = settings.djStemsServerUrl.ifBlank { stringResource(Res.string.dj_stems_server_desc) },
                    value = settings.djStemsServerUrl,
                    placeholder = stringResource(Res.string.dj_stems_server_placeholder),
                    enabled = stemsOn,
                ) { settings.djStemsServerUrl = it.trim() }
                text(
                    id = "djStemsServerKey",
                    title = stringResource(Res.string.dj_stems_key),
                    description = stringResource(Res.string.dj_stems_key_desc),
                    value = settings.djStemsServerKey,
                    placeholder = stringResource(Res.string.dj_stems_key_placeholder),
                    secret = true,
                    enabled = stemsOn,
                ) { settings.djStemsServerKey = it.trim() }
                custom(
                    id = "djStemsTest",
                    title = stringResource(Res.string.dj_stems_test),
                    description = stringResource(Res.string.dj_stems_test_desc),
                    enabled = stemsOn,
                ) {
                    DjStemsTestRow(
                        title = stringResource(Res.string.dj_stems_test),
                        description = stringResource(Res.string.dj_stems_test_desc),
                        enabled = stemsOn,
                    )
                }
            }
        }
        group("djBrain", stringResource(Res.string.dj_section_brain)) {
            switch(
                id = "djAiEnabled",
                title = stringResource(Res.string.dj_ai),
                description = stringResource(Res.string.dj_ai_desc),
                checked = settings.djAiEnabled,
                enabled = settings.djModeEnabled,
            ) {
                settings.djAiEnabled = it
            }
            // Ordered best-first by capability for this factual lookup; "Shared" reuses the
            // lyrics-translation AI. Gemini is the tested default and has a free tier.
            val djAiProviderChoices =
                listOf(
                    SettingsChoice("", stringResource(Res.string.dj_ai_shared)),
                    SettingsChoice("Gemini", lyricsAiProviderLabel("Gemini")),
                    SettingsChoice("OpenRouter", lyricsAiProviderLabel("OpenRouter")),
                    SettingsChoice("Anthropic", lyricsAiProviderLabel("Anthropic")),
                    SettingsChoice("OpenAI-compatible", lyricsAiProviderLabel("OpenAI-compatible")),
                    SettingsChoice("XAi", lyricsAiProviderLabel("XAi")),
                    SettingsChoice("DeepSeek", lyricsAiProviderLabel("DeepSeek")),
                    SettingsChoice("Mistral", lyricsAiProviderLabel("Mistral")),
                    SettingsChoice("Perplexity", lyricsAiProviderLabel("Perplexity")),
                )
            choice(
                id = "djAiProvider",
                title = stringResource(Res.string.dj_ai_provider),
                description = stringResource(Res.string.dj_ai_provider_desc),
                valueLabel = djAiProviderChoices.firstOrNull { it.id == settings.djAiProvider }?.label,
                choices = djAiProviderChoices,
                selectedChoiceId = settings.djAiProvider,
                enabled = settings.djModeEnabled && settings.djAiEnabled,
            ) {
                // A model saved for one provider is meaningless for another, so reset to Automatic.
                // The key is kept per provider (djAiApiKeyFor), so switching never carries one over.
                settings.djAiModel = ""
                settings.djAiProvider = it
            }
            text(
                id = "djAiApiKey",
                title = stringResource(Res.string.dj_ai_api_key),
                description = stringResource(Res.string.dj_ai_api_key_desc),
                value = settings.djAiApiKeyFor(settings.djAiProvider),
                placeholder = stringResource(Res.string.dj_ai_api_key_placeholder),
                secret = true,
                enabled = settings.djModeEnabled && settings.djAiEnabled && settings.djAiProvider.isNotBlank(),
            ) {
                settings.setDjAiApiKey(settings.djAiProvider, it)
            }
            // When Shared, the DJ borrows the lyrics provider; otherwise it uses the dedicated one.
            // Both reach the same dynamic catalog, so the model list is populated from the API.
            val djProviderId = settings.djAiProvider.ifBlank { settings.lyricsAiProvider }
            val djPreset = AiProviderPresets.find(djProviderId)
            if (djPreset != null && djPreset.isAi) {
                val (djModelKey, djModelUrl) =
                    if (settings.djAiProvider.isBlank()) {
                        settings.lyricsAiCredentials(djProviderId)
                    } else {
                        settings.djAiApiKeyFor(djProviderId) to djPreset.endpoint
                    }
                val djModelsReady =
                    settings.djModeEnabled && settings.djAiEnabled &&
                        (djModelKey.isNotBlank() || djPreset.publicModelList || djPreset.keyless)
                custom(
                    id = "djAiModel",
                    title = stringResource(Res.string.dj_ai_model),
                    description = stringResource(Res.string.dj_ai_model_desc),
                    enabled = djModelsReady,
                ) {
                    AiModelPicker(
                        title = stringResource(Res.string.dj_ai_model),
                        description = stringResource(Res.string.dj_ai_model_desc),
                        preset = djPreset,
                        model = settings.djAiModel,
                        apiKey = djModelKey,
                        baseUrl = djModelUrl,
                        allowBlank = true,
                        premiumAllowed = true,
                        blankLabel = stringResource(Res.string.automatic),
                        enabled = djModelsReady,
                    ) { settings.djAiModel = it }
                }
                custom(
                    id = "djAiTest",
                    title = stringResource(Res.string.dj_ai_test),
                    description = stringResource(Res.string.dj_ai_test_desc),
                    enabled = djModelsReady,
                ) {
                    AiConnectionTestRow(
                        title = stringResource(Res.string.dj_ai_test),
                        description = stringResource(Res.string.dj_ai_test_desc),
                        enabled = djModelsReady,
                        credentials = { settings.djAiCredentials() },
                    )
                }
            }
        }
        group("djVoice", stringResource(Res.string.dj_section_voice)) {
            switch(
                id = "djVoiceEnabled",
                title = stringResource(Res.string.dj_voice),
                description = stringResource(Res.string.dj_voice_desc),
                checked = settings.djVoiceEnabled,
                enabled = settings.djModeEnabled,
            ) { settings.djVoiceEnabled = it }
            text(
                id = "djVoiceApiKey",
                title = stringResource(Res.string.dj_voice_api_key),
                description = stringResource(Res.string.dj_voice_api_key_desc),
                value = settings.djVoiceApiKey,
                placeholder = stringResource(Res.string.dj_ai_api_key_placeholder),
                secret = true,
                enabled = settings.djModeEnabled && settings.djVoiceEnabled,
            ) { settings.djVoiceApiKey = it }
            val djVoiceTestReady = settings.djModeEnabled && settings.djVoiceEnabled && settings.djVoiceApiKey.isNotBlank()
            custom(
                id = "djVoiceTest",
                title = stringResource(Res.string.dj_voice_test),
                description = stringResource(Res.string.dj_voice_test_desc),
                enabled = djVoiceTestReady,
            ) {
                DjVoiceTestRow(
                    title = stringResource(Res.string.dj_voice_test),
                    description = stringResource(Res.string.dj_voice_test_desc),
                    enabled = djVoiceTestReady,
                )
            }
        }
    }
}
