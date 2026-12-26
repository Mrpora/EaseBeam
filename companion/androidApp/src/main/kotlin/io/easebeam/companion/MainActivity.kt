package io.easebeam.companion

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import io.easebeam.companion.contract.FoldPosture
import io.easebeam.companion.discovery.TvDiscovery
import io.easebeam.companion.platform.initAndroidPlatform
import io.easebeam.companion.state.CompanionController
import io.easebeam.companion.storage.CompanionVault
import io.easebeam.companion.storage.SecureStorage
import io.easebeam.companion.ui.EaseBeamCompanionApp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var controller: CompanionController
    private val foldPosture = MutableStateFlow(FoldPosture())
    private val installer by lazy { provideFlavorInstaller() }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        initAndroidPlatform(this)

        controller = CompanionController(
            vault = CompanionVault(SecureStorage(this)),
            discovery = TvDiscovery(this),
        )

        // 折叠屏姿态监听（Tabletop 半折悬停 / Book 书本态，精确转换为 dp 避开铰链折痕）
        lifecycleScope.launch {
            WindowInfoTracker.getOrCreate(this@MainActivity)
                .windowLayoutInfo(this@MainActivity)
                .collectLatest { info ->
                    val fold = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull()
                    if (fold != null && fold.state == FoldingFeature.State.HALF_OPENED) {
                        val density = resources.displayMetrics.density.coerceAtLeast(1f)
                        val b = fold.bounds
                        foldPosture.value = FoldPosture(
                            isHalfOpened = true,
                            isHorizontalHinge = fold.orientation == FoldingFeature.Orientation.HORIZONTAL,
                            hingeTopDp = b.top / density,
                            hingeBottomDp = b.bottom / density,
                            hingeLeftDp = b.left / density,
                            hingeRightDp = b.right / density,
                        )
                    } else {
                        foldPosture.value = FoldPosture()
                    }
                }
        }

        setContent {
            val posture by foldPosture.collectAsState()
            EaseBeamCompanionApp(
                controller = controller,
                foldPosture = posture,
                installer = installer,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        controller.onForegroundChanged(true)
    }

    override fun onPause() {
        super.onPause()
        controller.onForegroundChanged(false)
    }
}
