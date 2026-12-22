package at.koerb.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.lifecycle.lifecycleScope
import at.koerb.PlatformActions
import at.koerb.android.refresh.HistoryWork
import at.koerb.android.refresh.RefreshWork
import at.koerb.android.refresh.SalesWork
import at.koerb.refresh.RefreshPolicy
import at.koerb.ui.App
import kotlinx.coroutines.launch
import kotlin.time.Clock

class MainActivity : ComponentActivity() {

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        // draws behind the system bars and picks dark or light status bar icons to match the theme
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val platform = object : PlatformActions {
            override fun requestRefresh() = RefreshWork.enqueueNow(this@MainActivity)
            override suspend fun scanBarcode(): String? = BarcodeScanner.scan(this@MainActivity)
            override fun requestHistoryImport(force: Boolean) {
                if (force) {
                    HistoryWork.enqueue(this@MainActivity, force = true)
                } else {
                    lifecycleScope.launch { HistoryWork.enqueueIfDue(this@MainActivity) }
                }
            }

            @Composable
            override fun BackHandler(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled, onBack)
        }
        setContent { App(koerb, platform) }
    }

    override fun onResume() {
        super.onResume()
        // "First open of the day": refresh unless today's (from 05:00) refresh already happened.
        lifecycleScope.launch {
            if (RefreshPolicy.isRefreshDue(koerb.repository.lastSuccessfulRefresh(), Clock.System.now())) {
                RefreshWork.enqueueNow(this@MainActivity)
            }
            HistoryWork.enqueueIfDue(this@MainActivity)
            SalesWork.enqueueIfDue(this@MainActivity)
        }
    }
}
