package com.beambox.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.beambox.app.ui.BeamboxTheme
import com.beambox.app.ui.MainScreen
import com.beambox.app.ui.MainViewModel

// FragmentActivity rather than ComponentActivity: androidx BiometricPrompt
// requires one to host its dialog fragment.
class MainActivity : FragmentActivity() {

    private val vm: MainViewModel by viewModels()

    private val requestPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            // Auto-reconnect could not start without BLE permission.
            if (result.keys.any { it in blePermissions } && has(*blePermissions)) {
                vm.startAutoReconnect()
            }
        }

    private val blePermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // Pre-12, a BLE scan is gated on location instead.
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun has(vararg perms: String) = perms.all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    override fun onStop() {
        super.onStop()
        // A send countdown or confirmation must not go ahead while the app is out of sight.
        vm.onAppBackgrounded()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep dictated text out of the recent-apps thumbnail. Screenshots still work.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(false)
        // Dark status-bar icons in both themes: they sit on the tomato top bar.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT,
            ),
        )
        setContent {
            BeamboxTheme {
                MainScreen(
                    vm = vm,
                    onNeedAudioPermission = {
                        // Returns whether we may proceed now; the prompt result
                        // arrives asynchronously, so the user taps again after granting.
                        if (has(Manifest.permission.RECORD_AUDIO)) true
                        else { requestPermissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO)); false }
                    },
                    onNeedBlePermission = {
                        if (has(*blePermissions)) true
                        else { requestPermissions.launch(blePermissions); false }
                    },
                    onDownloadStarting = {
                        // The download runs in a foreground service either way;
                        // without this permission its progress notification is
                        // simply not shown, so never block on the answer.
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !has(Manifest.permission.POST_NOTIFICATIONS)
                        ) {
                            requestPermissions.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                        }
                    },
                )
            }
        }
    }
}
