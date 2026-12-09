package io.github.meow.android.design

import android.content.Context
import android.view.View
import io.github.meow.android.design.databinding.DesignSettingsCommonBinding
import io.github.meow.android.design.preference.category
import io.github.meow.android.design.preference.clickable
import io.github.meow.android.design.preference.preferenceScreen
import io.github.meow.android.design.preference.tips
import io.github.meow.android.design.util.applyFrom
import io.github.meow.android.design.util.bindAppBarElevation
import io.github.meow.android.design.util.layoutInflater
import io.github.meow.android.design.util.root

class ApkBrokenDesign(context: Context) : Design<ApkBrokenDesign.Request>(context) {
    data class Request(val url: String)

    private val binding = DesignSettingsCommonBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    init {
        binding.surface = surface

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)

        val screen = preferenceScreen(context) {
            tips(R.string.application_broken_tips)

            category(R.string.reinstall)

            clickable(
                title = R.string.google_play,
                summary = R.string.google_play_url
            ) {
                clicked {
                    requests.trySend(Request(context.getString(R.string.google_play_url)))
                }
            }

            clickable(
                title = R.string.github_releases,
                summary = R.string.github_releases_url
            ) {
                clicked {
                    requests.trySend(Request(context.getString(R.string.github_releases_url)))
                }
            }
        }

        binding.content.addView(screen.root)
    }
}