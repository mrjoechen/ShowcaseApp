package com.alpha.showcase.common.ui.settings

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ShowcaseSettingsModelTest {
    @Test
    fun sourceRefreshIntervalSurvivesSettingsPersistence() {
        assertEquals(listOf(0, 1, 3, 6, 12, 24), Settings.sourceRefreshOptions)
        for (hours in Settings.sourceRefreshOptions) {
            val settings = Settings(autoRefreshHours = hours)
            val saved = Json.encodeToString(Settings.serializer(), settings)
            assertEquals(hours, Json.decodeFromString<Settings>(saved).sourceRefreshIntervalHours)
        }
    }

    @Test
    fun sourceRefreshIsOffForLegacyOrUnsupportedSettings() {
        val json = Json { ignoreUnknownKeys = true }
        val legacy = json.decodeFromString<Settings>("""{"autoRefresh":false,"sortRule":3}""")
        assertEquals(3, legacy.sortRule)
        assertEquals(0, legacy.sourceRefreshIntervalHours)
        assertEquals(0, Settings(autoRefreshHours = 2).sourceRefreshIntervalHours)
        assertEquals(0, Settings(autoRefreshHours = -1).sourceRefreshIntervalHours)
    }

    @Test
    fun newStylesHaveUsableDefaultsForOlderConfigurations() {
        val settings = Settings()

        assertEquals(5, settings.squareMode.interval)
        assertEquals(320, settings.squareMode.squareSize)
        assertEquals(120, settings.squareMode.focusScale)
        assertEquals(12, settings.squareMode.spacing)
        assertEquals(900, settings.squareMode.transitionDuration)
        assertEquals(0, settings.squareMode.displayMode)

        assertEquals(0, settings.waterfallMode.orientation)
        assertEquals(3, settings.waterfallMode.laneCount)
        assertEquals(0, settings.waterfallMode.scrollMode)
        assertEquals(5, settings.waterfallMode.scrollSpeed)
        assertEquals(8, settings.waterfallMode.spacing)
    }

    @Test
    fun styleRegistryRoundTripsSquareAndWaterfallValues() {
        assertEquals(
            ShowcaseMode.Square,
            ShowcaseMode.fromValue(SHOWCASE_MODE_SQUARE)
        )
        assertEquals(
            ShowcaseMode.Waterfall,
            ShowcaseMode.fromValue(SHOWCASE_MODE_WATERFALL)
        )
        assertEquals("Square", getModeName(SHOWCASE_MODE_SQUARE))
        assertEquals("Waterfall", getModeName(SHOWCASE_MODE_WATERFALL))
    }
}
