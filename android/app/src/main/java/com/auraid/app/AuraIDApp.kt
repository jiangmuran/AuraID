package com.auraid.app

import android.app.Application
import com.auraid.app.data.ActionClient
import com.auraid.app.data.FacePackStore
import com.auraid.app.data.OtaSyncClient
import com.auraid.app.engine.InspireFaceEngine

class AuraIDApp : Application() {
    lateinit var store: FacePackStore
        private set

    lateinit var otaClient: OtaSyncClient
        private set

    lateinit var actionClient: ActionClient
        private set

    lateinit var engine: InspireFaceEngine
        private set

    override fun onCreate() {
        super.onCreate()
        store = FacePackStore(this)
        otaClient = OtaSyncClient(store)
        actionClient = ActionClient(store)
        engine = InspireFaceEngine(this, store)
    }
}
