package io.github.meow.android.design

import android.content.Context
import android.view.View
import io.github.meow.android.design.databinding.DesignSettingsBinding
import io.github.meow.android.design.util.applyFrom
import io.github.meow.android.design.util.bindAppBarElevation
import io.github.meow.android.design.util.layoutInflater
import io.github.meow.android.design.util.root

class SettingsDesign(context: Context) : Design<SettingsDesign.Request>(context) {
    enum class Request {
        StartApp, StartNetwork, StartOverride,
    }

    private val binding = DesignSettingsBinding
        .inflate(context.layoutInflater, context.root, false)

    override val root: View
        get() = binding.root

    init {
        binding.self = this

        binding.activityBarLayout.applyFrom(context)

        binding.scrollRoot.bindAppBarElevation(binding.activityBarLayout)
    }

    fun request(request: Request) {
        requests.trySend(request)
    }
}