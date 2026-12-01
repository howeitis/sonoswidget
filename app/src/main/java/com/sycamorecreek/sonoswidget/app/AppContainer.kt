package com.sycamorecreek.sonoswidget.app

import android.content.Context
import com.sycamorecreek.sonoswidget.data.SonosPreferences
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.sonos.cloud.CloudSonosController
import com.sycamorecreek.sonoswidget.sonos.cloud.SonosCloudApi
import com.sycamorecreek.sonoswidget.sonos.cloud.SonosOAuthManager
import com.sycamorecreek.sonoswidget.sonos.cloud.TokenStore
import com.sycamorecreek.sonoswidget.sonos.local.LocalSonosController
import com.sycamorecreek.sonoswidget.sonos.local.MdnsDiscovery
import com.sycamorecreek.sonoswidget.sonos.local.SonosControlActions
import com.sycamorecreek.sonoswidget.sonos.local.SonosGenaSubscriber
import com.sycamorecreek.sonoswidget.sonos.local.SonosSoapClient
import com.sycamorecreek.sonoswidget.sonos.local.SsdpDiscovery
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Lightweight manual dependency container owned by [SonosApplication].
 *
 * Centralizes shared singletons — notably a single base [OkHttpClient] whose
 * thread pool and connection pool are shared across SOAP, SSDP, Cloud API,
 * OAuth, Coil artwork loading, and speaker liveness probes.
 */
class AppContainer(context: Context) {

    private val appContext = context.applicationContext

    val baseHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
    }

    val cloudHttpClient: OkHttpClient by lazy {
        baseHttpClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    val speakerProbeClient: OkHttpClient by lazy {
        baseHttpClient.newBuilder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(1500, TimeUnit.MILLISECONDS)
            .build()
    }

    val preferences: SonosPreferences by lazy { SonosPreferences(appContext) }
    val tokenStore: TokenStore by lazy { TokenStore(appContext) }
    val oAuthManager: SonosOAuthManager by lazy { SonosOAuthManager(tokenStore, cloudHttpClient) }
    val cloudApi: SonosCloudApi by lazy { SonosCloudApi(cloudHttpClient) }
    val cloudController: CloudSonosController by lazy { CloudSonosController(oAuthManager, cloudApi) }

    val soapClient: SonosSoapClient by lazy { SonosSoapClient(baseHttpClient) }
    val controlActions: SonosControlActions by lazy { SonosControlActions(soapClient) }
    val ssdpDiscovery: SsdpDiscovery by lazy { SsdpDiscovery(baseHttpClient) }
    val mdnsDiscovery: MdnsDiscovery by lazy { MdnsDiscovery() }
    val localController: LocalSonosController by lazy {
        LocalSonosController(ssdpDiscovery, mdnsDiscovery, controlActions)
    }
    val genaSubscriber: SonosGenaSubscriber by lazy { SonosGenaSubscriber(baseHttpClient) }

    val repository: SonosRepository by lazy {
        SonosRepository.create(
            context = appContext,
            controller = localController,
            preferences = preferences,
            oAuthManager = oAuthManager,
            cloudController = cloudController,
            probeClient = speakerProbeClient
        )
    }
}
