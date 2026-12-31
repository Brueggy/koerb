package at.koerb.android

import android.app.Application
import at.koerb.AppContainer
import at.koerb.android.refresh.DailyAlarm
import at.koerb.data.buildKoerbDatabase
import at.koerb.data.koerbDatabaseBuilder

class KoerbApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(
            buildKoerbDatabase(koerbDatabaseBuilder(this)),
            appVersion = packageManager.getPackageInfo(packageName, 0).versionName,
        )
        Notifications.createChannels(this)
        DailyAlarm.schedule(this)
    }
}

val android.content.Context.koerb: AppContainer get() = (applicationContext as KoerbApp).container
