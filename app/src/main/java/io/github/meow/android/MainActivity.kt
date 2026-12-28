package io.github.meow.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import io.github.meow.android.common.log.Log
import io.github.meow.android.common.util.intent
import io.github.meow.android.common.util.ticker
import io.github.meow.android.design.MainDesign
import io.github.meow.android.design.ui.ToastDuration
import io.github.meow.android.store.TipsStore
import io.github.meow.android.util.StartClashResult
import io.github.meow.android.util.startClashService
import io.github.meow.android.util.stopClashService
import io.github.meow.android.util.withClash
import io.github.meow.android.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : BaseActivity<MainDesign>() {
    private var notificationPermissionRequested = false

    override suspend fun main() {
        val design = MainDesign(this)

        setContentDesign(design)

        launch(Dispatchers.IO) {
            showUpdatedTips(design)
        }

        design.fetch()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))
        var startingUntil = 0L

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart,
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> {
                            if (it == Event.ActivityStart ||
                                it == Event.ServiceRecreated ||
                                it == Event.ClashStart ||
                                it == Event.ClashStop
                            ) {
                                startingUntil = 0L
                            }
                            design.fetch()
                        }
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning) {
                                startingUntil = 0L
                                stopClashService()
                            } else if (SystemClock.elapsedRealtime() >= startingUntil) {
                                if (design.startClash()) {
                                    startingUntil = SystemClock.elapsedRealtime() + START_DEBOUNCE_MS
                                }
                            }
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs ->
                            startActivity(LogsActivity::class.intent)
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp ->
                            startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            design.showAbout(queryAppVersionName())
                    }
                }
                if (clashRunning && activityStarted) {
                    ticker.onReceive {
                        design.fetchTraffic()
                    }
                }
            }
        }
    }

    private suspend fun showUpdatedTips(design: MainDesign) {
        val tips = TipsStore(this)

        if (tips.primaryVersion != TipsStore.CURRENT_PRIMARY_VERSION) {
            tips.primaryVersion = TipsStore.CURRENT_PRIMARY_VERSION

            val pkg = packageManager.getPackageInfo(packageName, 0)

            if (pkg.firstInstallTime != pkg.lastUpdateTime) {
                design.showUpdatedTips()
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        withProfile {
            setProfileName(queryActive()?.name)
        }
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash(): Boolean {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(R.string.no_profile_selected, ToastDuration.Long) {
                setAction(R.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return false
        }

        if (!notificationPermissionRequested &&
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequested = true
            runCatching {
                startActivityForResult(
                    ActivityResultContracts.RequestPermission(),
                    Manifest.permission.POST_NOTIFICATIONS
                )
            }
        }

        return try {
            when (val start = startClashService()) {
                StartClashResult.Started -> true
                StartClashResult.BackgroundStartBlocked -> {
                    Log.w("Start VPN from MainActivity blocked by system")
                    design?.showToast(R.string.unable_to_start_vpn, ToastDuration.Long)
                    false
                }
                is StartClashResult.VpnConsentRequired -> {
                    val result = startActivityForResult(
                        ActivityResultContracts.StartActivityForResult(),
                        start.intent
                    )

                    if (result.resultCode == RESULT_OK) {
                        when (startClashService()) {
                            StartClashResult.Started -> true
                            is StartClashResult.VpnConsentRequired -> {
                                Log.w("VPN consent still required after approval in MainActivity")
                                design?.showToast(R.string.unable_to_start_vpn, ToastDuration.Long)
                                false
                            }
                            StartClashResult.BackgroundStartBlocked -> {
                                Log.w("Start VPN after approval blocked by system")
                                design?.showToast(R.string.unable_to_start_vpn, ToastDuration.Long)
                                false
                            }
                        }
                    } else {
                        false
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("Start VPN from MainActivity: $e", e)
            design?.showToast(R.string.unable_to_start_vpn, ToastDuration.Long)
            false
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName
        }
    }

    companion object {
        private const val START_DEBOUNCE_MS = 2_000L
    }
}