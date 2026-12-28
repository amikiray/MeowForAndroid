package io.github.meow.android

import android.content.pm.PackageManager
import io.github.meow.android.common.compat.getDrawableCompat
import io.github.meow.android.common.constants.Metadata
import io.github.meow.android.core.Clash
import io.github.meow.android.design.OverrideSettingsDesign
import io.github.meow.android.design.model.AppInfo
import io.github.meow.android.design.util.toAppInfo
import io.github.meow.android.service.store.ServiceStore
import io.github.meow.android.util.withClash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext

class OverrideSettingsActivity : BaseActivity<OverrideSettingsDesign>() {
    override suspend fun main() {
        val configuration = withClash { queryOverride(Clash.OverrideSlot.Persist) }
        val service = ServiceStore(this)

        var resetRequested = false

        defer {
            if (!resetRequested) {
                withClash {
                    patchOverride(Clash.OverrideSlot.Persist, configuration)
                }
            }
        }

        val design = OverrideSettingsDesign(
            this,
            configuration
        )

        setContentDesign(design)

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    if (it == Event.ActivityStop && !resetRequested) {
                        withClash {
                            patchOverride(Clash.OverrideSlot.Persist, configuration)
                        }
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        OverrideSettingsDesign.Request.ResetOverride -> {
                            if (design.requestResetConfirm()) {
                                resetRequested = true
                                defer {
                                    service.sideloadGeoip = ""

                                    withClash {
                                        clearOverride(Clash.OverrideSlot.Persist)
                                    }
                                }

                                finish()
                            }
                        }
                        OverrideSettingsDesign.Request.EditSideloadGeoip -> {
                            withContext(Dispatchers.IO) {
                                val list = querySideloadProviders()
                                val initial = service.sideloadGeoip
                                val exist = list.any { info -> info.packageName == initial }

                                val selected = design.requestSelectSideload(
                                    if (exist) initial else "",
                                    list
                                )
                                if (selected != initial) {
                                    service.sideloadGeoip = selected
                                    withClash {
                                        patchOverride(Clash.OverrideSlot.Persist, configuration)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun querySideloadProviders(): List<AppInfo> {
        val apps = packageManager.getInstalledPackages(PackageManager.GET_META_DATA)
            .filter {
                it.applicationInfo.metaData?.containsKey(Metadata.GEOIP_FILE_NAME)
                    ?: false
            }
            .map { it.toAppInfo(packageManager) }

        return listOf(
            AppInfo(
                packageName = "",
                label = getString(R.string.use_built_in),
                icon = getDrawableCompat(R.drawable.ic_baseline_work)!!,
                installTime = 0,
                updateDate = 0,
            )
        ) + apps
    }
}