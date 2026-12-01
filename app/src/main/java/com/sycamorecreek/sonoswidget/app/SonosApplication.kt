package com.sycamorecreek.sonoswidget.app

import android.app.Application
import android.content.Context
import com.sycamorecreek.sonoswidget.service.AlbumArtLoader

/**
 * SonosWidget Application class.
 *
 * Owns the process-wide [AppContainer] so Activity, Service, WorkManager
 * workers, and Glance ActionCallbacks share the exact same repository,
 * OAuth session, preferences, and OkHttp connection pool.
 */
class SonosApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        AlbumArtLoader.configureHttpClient(container.cloudHttpClient)
    }

    companion object {
        fun containerFrom(context: Context): AppContainer? =
            (context.applicationContext as? SonosApplication)?.container
    }
}
