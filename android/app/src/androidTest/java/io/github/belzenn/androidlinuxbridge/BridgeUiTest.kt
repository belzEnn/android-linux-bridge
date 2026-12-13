package io.github.belzenn.androidlinuxbridge

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import io.github.belzenn.androidlinuxbridge.connection.ConnectionStatus
import io.github.belzenn.androidlinuxbridge.ui.BridgeApp
import io.github.belzenn.androidlinuxbridge.ui.SetupStatus
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class BridgeUiTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val ready = SetupStatus(true, true, true, true)

    @Before fun resetAppearance() {
        context.getSharedPreferences("bridge_appearance", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun show(
        setup: State<SetupStatus>,
        widthDp: Int? = null,
        restoration: StateRestorationTester? = null,
        onClipboard: () -> Unit = {},
    ) {
        val content: @Composable () -> Unit = {
            val window = LocalWindowInfo.current
            val widthPx = widthDp?.let { with(LocalDensity.current) { it.dp.roundToPx() } }
            val testWindow = if (widthPx == null) window else object : WindowInfo by window {
                override val containerSize: IntSize get() = IntSize(widthPx, window.containerSize.height)
            }
            CompositionLocalProvider(LocalWindowInfo provides testWindow) {
                BridgeApp(
                    setup = setup.value,
                    phoneName = "Android test device",
                    onNotificationAccess = {},
                    onPermissions = {},
                    onAppSettings = {},
                    onNotificationSettings = {},
                    onBatterySettings = {},
                    onComputerSelected = {},
                    onReconnect = {},
                    onAddClipboardTile = {},
                    onOpenClipboard = onClipboard,
                )
            }
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
    }

    private fun navigate(label: String) = compose.onNodeWithTag("nav-$label").performClick().assertIsSelected()

    @Test fun missingAccessShowsSetupAndUpdatesAfterGrant() {
        val setup = mutableStateOf(SetupStatus())
        show(setup)
        compose.onNodeWithText("Set up your bridge").assertIsDisplayed()
        compose.runOnIdle { setup.value = ready }
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
    }

    @Test fun setupOnlyShowsMissingPermissionsAndRemovesGrantedOnes() {
        val setup = mutableStateOf(SetupStatus(true, false, false, true))
        show(setup)
        compose.onNodeWithText("Notification access").assertDoesNotExist()
        compose.onNodeWithText("Background activity").assertDoesNotExist()
        compose.onNodeWithText("App notifications").assertIsDisplayed()
        compose.onNodeWithText("Local network").assertIsDisplayed()
        compose.runOnIdle { setup.value = setup.value.copy(notifications = true) }
        compose.onNodeWithText("App notifications").assertDoesNotExist()
        compose.onNodeWithText("Local network").assertIsDisplayed()
        compose.runOnIdle { setup.value = setup.value.copy(localNetwork = true) }
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
    }

    @Test fun manuallyOpenedSetupClosesWhenEverythingIsEnabled() {
        val setup = mutableStateOf(SetupStatus(true, true, true, false))
        show(setup)
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
        compose.onNodeWithText("Finish setup").assertDoesNotExist()
        navigate("Settings")
        compose.onNodeWithText("Permissions & background").performClick()
        compose.onNodeWithText("Set up your bridge").assertIsDisplayed()
        compose.runOnIdle { setup.value = ready }
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
        compose.onNodeWithText("All permissions enabled").assertIsDisplayed()
        compose.onNodeWithText("Permissions & background").assertHasNoClickAction()
    }

    @Test fun dismissedSetupCanBeReopenedFromSettings() {
        show(mutableStateOf(SetupStatus()))
        compose.onNodeWithText("Continue").performClick()
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
        navigate("Settings")
        compose.onNodeWithText("Permissions & background").performClick()
        compose.onNodeWithText("Set up your bridge").assertIsDisplayed()
    }

    @Test fun bottomNavigationRestoresSelectionAndPersistsTheme() {
        val restoration = StateRestorationTester(compose)
        show(mutableStateOf(ready), widthDp = 839, restoration = restoration)
        compose.onNodeWithTag("navigation-bar").assertIsDisplayed()
        compose.onNodeWithText("Set up your bridge").assertDoesNotExist()
        navigate("Settings")
        compose.onNodeWithText("System").assertIsSelected()
        compose.onNodeWithText("Dark").performClick().assertIsSelected()
        compose.runOnIdle {
            assertEquals("dark", context.getSharedPreferences("bridge_appearance", Context.MODE_PRIVATE).getString("theme", null))
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("nav-Settings").assertIsSelected()
        compose.onNodeWithText("Dark").assertIsSelected()
        compose.onNodeWithText("Light").performClick().assertIsSelected()
        compose.onNodeWithText("System").performClick().assertIsSelected()
        compose.onNodeWithText("Notifications").assertDoesNotExist()
        compose.onNodeWithText("Devices").assertDoesNotExist()
        navigate("Logs")
        compose.onNodeWithText("Connection activity").assertIsDisplayed()
        pressBack()
        compose.onNodeWithTag("nav-Home").assertIsSelected()
        compose.onNodeWithText("Find computers").performClick()
        compose.onNodeWithText("Nearby computers").performScrollTo().assertIsDisplayed()
        navigate("Logs")
        navigate("Home")
        compose.onNodeWithText("Nearby computers").assertExists()
    }

    @Test fun wideWindowsUseNavigationRail() {
        show(mutableStateOf(ready), widthDp = 840)
        compose.onNodeWithTag("navigation-rail").assertIsDisplayed()
        compose.onNodeWithTag("navigation-bar").assertDoesNotExist()
        navigate("Logs")
        compose.onNodeWithText("Connection activity").assertIsDisplayed()
    }

    @Test fun connectionCardFollowsTransportAndClipboardIsAvailableOffline() {
        val originalStatus = BridgeState.connectionStatus.value
        val originalBluetooth = BridgeState.usingBluetooth.value
        var opened = 0
        try {
            BridgeState.connectionStatus.value = ConnectionStatus.DISCONNECTED
            show(mutableStateOf(ready), onClipboard = { opened++ })
            compose.onNodeWithText("Disconnected").assertIsDisplayed()
            compose.onNodeWithText("Clipboard history").performClick()
            compose.runOnIdle {
                assertEquals(1, opened)
                BridgeState.usingBluetooth.value = false
                BridgeState.connectionStatus.value = ConnectionStatus.CONNECTING
            }
            compose.onNodeWithText("Connecting…").assertIsDisplayed()
            compose.runOnIdle { BridgeState.connectionStatus.value = ConnectionStatus.AWAITING_APPROVAL }
            compose.onNodeWithText("Waiting for confirmation").assertIsDisplayed()
            compose.runOnIdle { BridgeState.connectionStatus.value = ConnectionStatus.CONNECTED }
            compose.onNodeWithText("Connected via Wi-Fi").assertIsDisplayed()
            compose.runOnIdle { BridgeState.usingBluetooth.value = true }
            compose.onNodeWithText("Connected via Bluetooth").assertIsDisplayed()
            compose.runOnIdle { BridgeState.connectionStatus.value = ConnectionStatus.RECONNECT_REQUIRED }
            compose.onNodeWithText("Reconnect required").assertIsDisplayed()
        } finally {
            compose.runOnIdle {
                BridgeState.usingBluetooth.value = originalBluetooth
                BridgeState.connectionStatus.value = originalStatus
            }
        }
    }

    @Test fun forgetPairingIsInSettings() {
        val originalHost = BridgeState.serverHost.value
        val originalStatus = BridgeState.connectionStatus.value
        try {
            BridgeState.serverHost.value = "computer.local"
            BridgeState.connectionStatus.value = ConnectionStatus.DISCONNECTED
            show(mutableStateOf(ready))
            compose.onNodeWithText("Reconnect").assertIsDisplayed()
            compose.onNodeWithText("Forget pairing").assertDoesNotExist()
            navigate("Settings")
            compose.onNodeWithText("Forget pairing").performScrollTo().performClick()
            compose.onNodeWithText("Forget computer key?").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Forget computer key?").assertDoesNotExist()
        } finally {
            compose.runOnIdle {
                BridgeState.serverHost.value = originalHost
                BridgeState.connectionStatus.value = originalStatus
            }
        }
    }
}
