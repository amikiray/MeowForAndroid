package io.github.meow.android

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.meow.android.common.log.Log
import io.github.meow.android.util.startClashService

/**
 * Obtains VPN consent when a start request comes from a context that cannot handle an
 * activity result itself (the Quick Settings tile). The system confirmation dialog is
 * launched, and the service is started once the user grants permission.
 */
class VpnRequestActivity : ComponentActivity() {
    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            try {
                if (startClashService() != null) {
                    Log.w("VPN consent still required after user approval")
                    showStartError()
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

        val request = try {
            startClashService()
        } catch (e: Exception) {
            Log.w("Prepare VPN from tile: $e", e)
            showStartError()
            finish()
            return
        }

        if (request == null) {
            finish()
            return
        }

        try {
            vpnConsentLauncher.launch(request)
        } catch (e: Exception) {
            Log.w("Launch VPN consent dialog: $e", e)
            showStartError()
            finish()
        }
    }

    private fun showStartError() {
        Toast.makeText(this, R.string.unable_to_start_vpn, Toast.LENGTH_LONG).show()
    }
}
