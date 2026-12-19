package com.adagiostream.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.adagiostream.android.service.account.AccountManager
import com.adagiostream.android.service.audiobookshelf.AudiobookPlaybackCoordinator
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidc
import com.adagiostream.android.service.audiobookshelf.AudiobookshelfOidcCallbackBus
import com.adagiostream.android.service.player.AudioPlaybackService
import com.adagiostream.android.ui.MainScreen
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject
    lateinit var oidcCallbacks: AudiobookshelfOidcCallbackBus

    @Inject
    lateinit var audiobookPlaybackCoordinator: AudiobookPlaybackCoordinator

    @Inject
    lateinit var accountManager: AccountManager

    // Media notification (lock screen / QS controls) is invisible until the
    // user grants POST_NOTIFICATIONS on Android 13+ (beads_adagio-2kd).
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        ContextCompat.startForegroundService(
            this, Intent(this, AudioPlaybackService::class.java)
        )
        setContent {
            MainScreen()
        }
        // Only a true cold start delivers a fresh deep link — a config-change
        // recreation must not replay an already-consumed OIDC callback.
        if (savedInstanceState == null) {
            handleOidcCallback(intent)
        }
    }

    // launchMode="singleTask" routes the adagiostream://oauth redirect here,
    // clearing the Custom Tab above this activity so the in-progress
    // AddAccount ViewModel (which holds the flow state) is still alive.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleOidcCallback(intent)
    }

    /**
     * Forwards an `adagiostream://oauth` OIDC redirect to the flow bus. The
     * URL carries the authorization code — it is never logged.
     */
    private fun handleOidcCallback(intent: Intent?) {
        val url = intent?.dataString ?: return
        if (url.startsWith(AudiobookshelfOidc.REDIRECT_URI)) {
            oidcCallbacks.publish(url)
        }
    }

    override fun onStart() {
        super.onStart()
        lifecycleScope.launch { accountManager.retryUnreadableAccounts() }
    }

    override fun onStop() {
        super.onStop()
        // Audiobook forced sync + offline-queue flush on app background
        // (beads_adagio-59p.1.5) — mirrors iOS's background sync trigger.
        audiobookPlaybackCoordinator.onAppBackground()
    }
}
