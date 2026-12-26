package app.onritsu.android

import android.app.SearchManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import app.onritsu.android.ui.AppContent
import app.onritsu.android.ui.MainViewModel
import app.onritsu.android.ui.StorageFull
import app.onritsu.android.ui.shouldHandleLaunchIntent

class MainActivity : ComponentActivity() {
    private val model: MainViewModel by viewModels()
    private var isStorageFull = false
    private var hasNewIntent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The app draws the bar's background itself. The default is a light one up to Android 9, also in the dark theme.
        enableEdgeToEdge(navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT))
        // Needed below Android 11 for the keyboard insets that imePadding() reads.
        @Suppress("DEPRECATION")
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        hasNewIntent = shouldHandleLaunchIntent(restored = savedInstanceState != null, launchedFromHistory = fromHistory)
        open()
    }

    private fun open() {
        val app = application as OnritsuApp
        isStorageFull = !app.hasRoomToStart()
        if (isStorageFull) return setContent { StorageFull(app.repository.prefs.themeMode, onRetry = ::goOn) }

        model.repository.startupRefresh()
        if (hasNewIntent) handleIntent(intent)
        setContent { AppContent(model) }
    }

    private fun goOn() {
        if (isStorageFull) open()
        if (isStorageFull) return
        model.repository.refreshOnReturn()
        model.finder.resume()
    }

    override fun onStart() {
        super.onStart()
        goOn()
    }

    override fun onStop() {
        if (!isStorageFull) model.finder.pause()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isStorageFull) hasNewIntent = true else handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        val uris = when (intent.action) {
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH ->
                return model.playSpoken(intent.getStringExtra(SearchManager.QUERY).orEmpty(), intent.extras)
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        if (uris.isEmpty()) model.show("Import failed") else model.importShared(uris)
    }
}
