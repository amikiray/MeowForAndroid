package io.github.meow.android.common.constants

import android.content.ComponentName
import io.github.meow.android.common.util.packageName

object Components {
    private const val componentsPackageName = "io.github.meow.android"

    val MAIN_ACTIVITY = ComponentName(packageName, "$componentsPackageName.MainActivity")
    val PROPERTIES_ACTIVITY = ComponentName(packageName, "$componentsPackageName.PropertiesActivity")
    val TILE_SERVICE = ComponentName(packageName, "$componentsPackageName.TileService")
}