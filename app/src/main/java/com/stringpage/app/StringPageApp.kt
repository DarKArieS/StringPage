package com.stringpage.app

import android.app.Application

class StringPageApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppStrings.init(this)
    }
}
