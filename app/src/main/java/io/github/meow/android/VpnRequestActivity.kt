package io.github.meow.android

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.meow.android.common.log.Log
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService

/**
 * Starts the service from a foreground activity context when invoked from the Quick Settings
 * tile — either to obtain system VPN consent (which a TileService cannot receive a result
 * from) or as a foreground fallback when background service start is restricted.
 */
class VpnRequestActivity : ComponentActivity() {
    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            try {
                when (startClashService()) {
                    StartClashResult.Started -> Unit
                    is StartClashResult.VpnConsentRequired -> {
                        Log.w("VPN consent still required after user approval")
                        showStartError()
                    }
                    StartClashResult.BackgroundStartBlocked -> {
                        Log.w("Service start blocked after VPN approval")
                        showStartError()
                    }
                }
            } catch (e: Exception) {
                Log.w("Start VPN after consent: $e", e)
                showStartError()
            }
        }

        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // On a configuration change the pending consent result is restored by the
        // activity-result registry; don't launch a duplicate confirmation dialog.
        if (savedInstanceState != null) {
            return
        }

        val result = try {
            startClashService()
        } catch (e: Exception) {
            Log.w("Prepare VPN from tile: $e", e)
            showStartError()
            finish()
            return
        }

        when (result) {
            StartClashResult.Started -> finish()
            StartClashResult.BackgroundStartBlocked -> {
                Log.w("Service start blocked even from VpnRequestActivity")
                showStartError()
                finish()
            }
            is StartClashResult.VpnConsentRequired -> {
                try {
                    vpnConsentLauncher.launch(result.intent)
                } catch (e: Exception) {
                    Log.w("Launch VPN consent dialog: $e", e)
                    showStartError()
                    finish()
                }
            }
        }
    }

    private fun showStartError() {
        Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
    }
}
