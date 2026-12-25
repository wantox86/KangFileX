package com.wantox86.kangfilex

import android.app.Application
import com.wantox86.kangfilex.di.AppContainer

class KangFileXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.instance = AppContainer(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Cache thumbnail murah dibangun ulang; lepas begitu app ke background.
        if (level >= TRIM_MEMORY_BACKGROUND) {
            AppContainer.instance?.thumbnailRepository?.clear()
            AppContainer.instance?.networkThumbnailRepository?.clear()
        }
    }
}
