package com.wantox86.kangfilex

import android.app.Application
import com.wantox86.kangfilex.di.AppContainer

class KangFileXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppContainer.instance = AppContainer(this)
    }
}
