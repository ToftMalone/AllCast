package com.allcast

import com.allcast.update.AppUpdater

/** The application of the Robolectric tests: nothing reaches the network. */
class FakeApp : AllcastApplication() {
    override val updater by lazy {
        object : AppUpdater(this, BuildConfig.VERSION_NAME) {
            override suspend fun check(autoInstall: Boolean, force: Boolean) = Unit
        }
    }
}
