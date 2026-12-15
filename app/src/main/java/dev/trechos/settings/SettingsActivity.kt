package dev.trechos.settings

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.trechos.settings.ui.navigation.SettingsApp
import dev.trechos.settings.ui.theme.TrechosTheme

/** Tela de configurações (Compose, no estilo do OneDepth). O teclado em si continua em Views. */
class SettingsActivity : ComponentActivity() {

    private lateinit var state: SettingsState

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dev.trechos.CrashLog.install(this)
        enableEdgeToEdge()
        state = SettingsState(this)
        state.requestedTab = intent?.getStringExtra(EXTRA_TAB)
        setContent {
            TrechosTheme(state.theme) {
                SettingsApp(state)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_TAB)?.let { state.requestedTab = it }
    }

    override fun onResume() {
        super.onResume()
        state.resumeTick++
        state.refreshCrash()
    }

    companion object {
        /** Aba para abrir direto (nome de SettingsDestinations, ex.: "METRICS"). */
        const val EXTRA_TAB = "aba"
    }
}
