package io.cocode.app.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.cocode.app.R
import io.cocode.app.runtime.SharedStorageState
import io.cocode.app.runtime.SharedStorageStatus
import io.cocode.app.ui.theme.CoCodeTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedStorageComposeTest {
    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun s(id: Int) = context.getString(id)

    private val changes = mutableListOf<Boolean>()

    private fun show(status: SharedStorageStatus) {
        compose.setContent {
            CoCodeTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SharedStorageCard(
                        state =
                            SharedStorageState(
                                status,
                                hostRoot = "/storage/emulated/0/CoCode",
                                restartRequired = false,
                            ),
                        serverRunning = false,
                        onEnabledChange = { changes += it },
                        onAllowAccess = {},
                        onCheckAgain = {},
                        onRestart = {},
                    )
                }
            }
        }
    }

    @Test
    fun enablingProjectSharingNeedsOnlyTheSwitch() {
        show(SharedStorageStatus.Off)
        compose.onNodeWithText(s(R.string.storage_title)).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(true), changes) }
    }

    @Test
    fun activeCardShowsOnlyTheProjectMapping() {
        show(SharedStorageStatus.Active)
        compose.onNodeWithText(s(R.string.guest_projects)).performScrollTo().assertIsDisplayed()
        listOf("~/.config/opencode", "~/.codex-shared", "~/.claude").forEach {
            compose.onNodeWithText(it).assertDoesNotExist()
        }
    }

    @Test
    fun disablingActiveSharingRequiresConfirmation() {
        show(SharedStorageStatus.Active)
        compose.onNodeWithText(s(R.string.storage_title)).performClick()
        compose.onNodeWithText(s(R.string.storage_off_dialog_title)).assertIsDisplayed()
        compose.runOnIdle { assertEquals(emptyList<Boolean>(), changes) }
        compose.onNode(hasText(s(R.string.turn_off)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle { assertEquals(listOf(false), changes) }
    }
}
