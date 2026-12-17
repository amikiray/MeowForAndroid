package io.github.meow.android.service

import android.content.Context
import android.content.SharedPreferences
import io.github.meow.android.common.Global
import io.github.meow.android.common.compat.currentProcessName
import io.github.meow.android.common.constants.Authorities
import rikka.preference.MultiProcessPreference
import rikka.preference.PreferenceProvider

class PreferenceProvider : PreferenceProvider() {
    override fun onCreatePreference(context: Context): SharedPreferences {
        return openLocalPreferences(context)
    }

    companion object {
        private const val FILE_NAME = "service"
        private const val LEGACY_UI_FILE_NAME = "ui"
        private const val KEY_ENABLE_VPN = "enable_vpn"

        @Volatile
        private var migratedEnableVpn = false

        private fun openLocalPreferences(context: Context): SharedPreferences {
            val prefs = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)
            if (!migratedEnableVpn) {
                synchronized(this) {
                    if (!migratedEnableVpn) {
                        if (!prefs.contains(KEY_ENABLE_VPN)) {
                            val uiPrefs = context.getSharedPreferences(
                                LEGACY_UI_FILE_NAME,
                                Context.MODE_PRIVATE
                            )
                            if (uiPrefs.contains(KEY_ENABLE_VPN)) {
                                prefs.edit()
                                    .putBoolean(
                                        KEY_ENABLE_VPN,
                                        uiPrefs.getBoolean(KEY_ENABLE_VPN, true)
                                    )
                                    .apply()
                            }
                        }
                        migratedEnableVpn = true
                    }
                }
            }
            return prefs
        }

        fun isServiceProcess(): Boolean {
            return Global.application.currentProcessName.endsWith(":background")
        }

        fun createSharedPreferencesFromContext(context: Context): SharedPreferences {
            return if (isServiceProcess()) {
                openLocalPreferences(context)
            } else {
                MultiProcessPreference(
                    context,
                    Authorities.SETTINGS_PROVIDER
                )
            }
        }
    }
}