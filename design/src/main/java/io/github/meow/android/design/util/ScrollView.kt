package io.github.meow.android.design.util

import io.github.meow.android.design.view.ObservableScrollView

val ObservableScrollView.isTop: Boolean
    get() = scrollX == 0 && scrollY == 0
