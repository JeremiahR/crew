package com.hudack.crew

import android.app.Application
import com.hudack.crew.model.AppModel
import com.hudack.crew.model.ConfigModel
import com.hudack.crew.model.SyncModel
import com.hudack.crew.voice.VoiceModel

class CrewApp : Application() {
    lateinit var appModel: AppModel
        private set
    lateinit var configModel: ConfigModel
        private set
    lateinit var syncModel: SyncModel
        private set
    lateinit var voiceModel: VoiceModel
        private set

    override fun onCreate() {
        super.onCreate()
        val app = AppModel(applicationContext)
        val config = ConfigModel(applicationContext)
        val sync = SyncModel(applicationContext, app)
        app.sync = sync
        sync.config = config
        config.sync = sync
        app.onConfigRequest = { req -> config.handleRequest(req) }

        appModel = app
        configModel = config
        syncModel = sync
        voiceModel = VoiceModel(applicationContext, app, config)
    }
}
