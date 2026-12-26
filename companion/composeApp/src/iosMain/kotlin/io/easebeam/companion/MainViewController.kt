package io.easebeam.companion

import androidx.compose.ui.window.ComposeUIViewController
import io.easebeam.companion.discovery.TvDiscovery
import io.easebeam.companion.state.CompanionController
import io.easebeam.companion.storage.CompanionVault
import io.easebeam.companion.storage.SecureStorage
import io.easebeam.companion.ui.EaseBeamCompanionApp
import platform.UIKit.UIViewController

fun MainViewController(): UIViewController {
    val controller = CompanionController(
        vault = CompanionVault(SecureStorage()),
        discovery = TvDiscovery(),
    )
    return ComposeUIViewController {
        EaseBeamCompanionApp(controller = controller)
    }
}
