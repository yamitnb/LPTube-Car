package com.lptube.car

import android.app.Application
import com.lptube.car.player.CarNetworkHelper
import com.lptube.car.rust.RustBridge

class LPTubeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CarNetworkHelper.ensureInternetNetworkBound(this)
        RustBridge.ensureInitialized(this)
    }
}
