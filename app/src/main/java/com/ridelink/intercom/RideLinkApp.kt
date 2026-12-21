package com.ridelink.intercom

import android.app.Application
import com.ridelink.intercom.service.IntercomController

class RideLinkApp : Application() {
    lateinit var controller: IntercomController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = IntercomController(this)
    }
}
