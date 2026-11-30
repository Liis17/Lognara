package com.lognara.client

import android.app.Application
import android.net.ConnectivityManager
import com.lognara.client.data.AndroidKeystoreTokenCipher
import com.lognara.client.data.AppSettingsStore
import com.lognara.client.data.CredentialsStore
import com.lognara.client.data.DeviceResponseCache
import com.lognara.client.data.GitHubReleaseUpdater
import com.lognara.client.data.LognaraApi
import com.lognara.client.data.UpdateChannel
import com.lognara.client.data.clearUpdateCache
import java.io.File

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
    private val connectivity = application.getSystemService(ConnectivityManager::class.java)
    val api = LognaraApi(
        responseCache = DeviceResponseCache(File(application.noBackupFilesDir, "dock-responses")),
        hasNetwork = { connectivity?.activeNetwork != null },
    )
    val updater = GitHubReleaseUpdater(application)

    fun getString(resourceId: Int, vararg formatArgs: Any): String = resourcesContext.getString(resourceId, *formatArgs)
}
