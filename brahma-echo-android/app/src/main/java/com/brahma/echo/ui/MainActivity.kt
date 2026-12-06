package com.brahma.echo.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableIntStateOf
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.core.content.ContextCompat
import com.brahma.echo.brain.Agent
import com.brahma.echo.data.Store
import com.brahma.echo.data.brainReady
import com.brahma.echo.voice.Listener
import com.brahma.echo.voice.Speaker

class MainActivity : ComponentActivity() {
    lateinit var listener: Listener
        private set

    /** Bumped when the screen comes back to the front so setup statuses refresh. */
    val resumeTick = mutableIntStateOf(0)

    private var pendingListen = false

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        resumeTick.intValue++
        if (granted && pendingListen) startListening()
        pendingListen = false
    }

    private val otherPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        resumeTick.intValue++
    }

    fun connectYouTube() {
        lifecycleScope.launch {
            com.brahma.echo.studio.YouTube.connect { url ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        listener = Listener(this)
        setContent { BrahmaTheme { BrahmaScreen(this) } }
        if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            otherPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
    }

    override fun onDestroy() {
        listener.stop()
        super.onDestroy()
    }

    private fun handleIntent(i: Intent?) {
        val wantsListen = i?.getBooleanExtra(EXTRA_LISTEN, false) == true ||
            i?.action == Intent.ACTION_ASSIST || i?.action == Intent.ACTION_VOICE_COMMAND
        if (wantsListen) {
            i?.removeExtra(EXTRA_LISTEN)
            window.decorView.post { toggleListening(forceStart = true) }
        }
    }

    fun granted(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    fun requestPermission(p: String) = otherPermission.launch(p)

    fun toggleListening(forceStart: Boolean = false) {
        if (listener.listening.value && !forceStart) { listener.stopAndSubmit(); return }
        Speaker.stop()
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            pendingListen = true
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startListening()
    }

    private fun startListening() {
        listener.start(
            Store.settings.value.voiceLang,
            onResult = { text -> send(text) },
            onError = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        )
    }

    fun send(text: String) {
        if (text.isBlank()) return
        if (!Store.settings.value.brainReady) {
            Store.addChat("user", text)
            Store.addChat("error", "Add your AI key (Gemini key or Puter token) in Setup first, then ask me again.")
            return
        }
        Agent.submit(this, text)
    }

    companion object {
        const val EXTRA_LISTEN = "brahma_listen"
    }
}
