package com.cruyfford.discplayer

import android.app.Application

/** Picks the interface language before any screen is drawn. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        L.init(this)
    }
}
