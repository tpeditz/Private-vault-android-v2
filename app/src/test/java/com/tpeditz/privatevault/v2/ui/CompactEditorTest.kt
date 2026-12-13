package com.tpeditz.privatevault.v2.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.tpeditz.privatevault.v2.data.ThemePreference
import com.tpeditz.privatevault.v2.ui.screens.LinkEditorScreen
import com.tpeditz.privatevault.v2.ui.theme.PrivateVaultTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CompactEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun linkSurvivesRecompositionWithNewIdentityAndOnlySavesExplicitly() {
        val draft = LinkDraft(null)
        draft.title.value = "Example"
        draft.url.value = "invalid"
        var landscape by mutableStateOf(false)
        var saves = 0
        var exits = 0
        var finish: ((String?) -> Unit)? = null
        compose.setContent {
            key(landscape) {
                PrivateVaultTheme(if (landscape) ThemePreference.DARK else ThemePreference.LIGHT) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.4f)) {
                        Box(Modifier.size(if (landscape) 480.dp else 320.dp, if (landscape) 235.dp else 480.dp)) {
                            LinkEditorScreen(null, VaultUiState(), { _, callback ->
                                saves++
                                finish = callback
                            }, { exits++ }, retained = draft)
                        }
                    }
                }
            }
        }
        fun submit() {
            compose.onNode(hasText("Save Link") and hasClickAction()).performScrollTo().assertIsDisplayed().performClick()
        }
        submit()
        compose.onNodeWithText("Enter an HTTP", substring = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("invalid").performScrollTo().performTextReplacement("https://example.org")
        compose.runOnIdle { landscape = true }
        compose.onNodeWithText("https://example.org").performScrollTo().assertIsDisplayed()
        assertEquals(0, saves)
        submit()
        compose.runOnIdle { landscape = false }
        compose.waitForIdle()
        compose.runOnIdle { finish!!("Retry save") }
        compose.onNodeWithText("Retry save").assertIsDisplayed()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText("https://example.org").performScrollTo().assertIsDisplayed()
        assertEquals(0, exits)
        submit()
        compose.runOnIdle { finish!!(null) }
        compose.waitForIdle()
        assertEquals(1, exits)
        assertEquals(2, saves)
    }
}
