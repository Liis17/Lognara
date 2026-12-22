package com.lognara.client

import android.app.Application
import android.net.ConnectivityManager
import com.lognara.client.data.AndroidKeystoreResponseCipher
import com.lognara.client.data.AndroidKeystoreTokenCipher
import com.lognara.client.data.AppSettingsStore
import com.lognara.client.data.CacheLimits
import com.lognara.client.data.CredentialsStore
import com.lognara.client.data.DeviceResponseCache
import com.lognara.client.data.GitHubReleaseUpdater
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.UpdateChannel
import com.lognara.client.data.clearUpdateCache
import com.lognara.client.data.defaultNetworkChanges
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first

class LognaraApplication : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        clearUpdateCache(File(cacheDir, "updates"))
        container = AppContainer(this)
    }
}

class AppContainer(application: Application) {
    private val resourcesContext = application.applicationContext
    val credentialsStore = CredentialsStore(application, AndroidKeystoreTokenCipher())
    val appSettingsStore = AppSettingsStore(application, UpdateChannel.from(BuildConfig.UPDATE_CHANNEL))
    val responseCache = DeviceResponseCache(
        directory = File(application.noBackupFilesDir, "dock-responses"),
        cipher = AndroidKeystoreResponseCipher(),
        limits = {
            try {
                appSettingsStore.settings.first().cacheLimits
            } catch (_: IOException) {
                CacheLimits()
            }
        },
    )
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    val api = LognaraApi(
        responseCache = responseCache,
        hasNetwork = { connectivity.activeNetwork != null },
        networkChanges = defaultNetworkChanges(connectivity),
    )
    val updater = GitHubReleaseUpdater(application)

    fun getString(resourceId: Int, vararg formatArgs: Any): String = resourcesContext.getString(resourceId, *formatArgs)
}
