package ceui.lisa.slinky

import android.app.Application
import ceui.lisa.slinky.billing.MembershipStore
import ceui.lisa.slinky.billing.PlayBillingManager
import ceui.lisa.slinky.core.PreferencePool
import ceui.lisa.slinky.mute.MuteStore
import ceui.lisa.slinky.network.RoomDB
import ceui.lisa.slinky.network.Settings
import ceui.lisa.slinky.network.search.PremiumSearch
import ceui.lisa.slinky.utils.SoundPlay
import com.tencent.mmkv.MMKV
import timber.log.Timber


class Slinky : Application() {

    override fun onCreate() {
        super.onCreate()
        RoomDB.attach(this)
        MuteStore.load()
        MMKV.initialize(this)
        SoundPlay.init(this)
        Timber.plant(Timber.DebugTree())
        Settings.loadSettings()
        PremiumSearch.initialize(this)
        PlayBillingManager.initialize(this)
        MembershipStore.refreshAsync()
        PreferencePool.load()
    }
}
