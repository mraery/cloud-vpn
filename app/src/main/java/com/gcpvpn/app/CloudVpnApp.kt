package com.gcpvpn.app

import android.app.Application

class CloudVpnApp : Application() {
    override fun onCreate() {
        super.onCreate()
        VpnManager.init(this)
    }
}
