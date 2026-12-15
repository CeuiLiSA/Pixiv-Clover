package ceui.lisa.slinky

import android.content.Intent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.children
import androidx.databinding.DataBindingUtil
import androidx.navigation.fragment.FragmentNavigator
import androidx.navigation.fragment.NavHostFragment
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.recyclerview.widget.RecyclerView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ceui.lisa.slinky.databinding.ItemDiscoverRanksBinding
import ceui.lisa.slinky.network.rank.ShaftRank
import ceui.lisa.slinky.ui.CenterFragment
import ceui.lisa.slinky.ui.DiscoverRanksHolder
import ceui.lisa.slinky.ui.ShaftRankFragment
import com.google.android.material.tabs.TabLayout
import com.scwang.smart.refresh.layout.SmartRefreshLayout
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RankSmokeTest {
    @Test fun openRanks() {
        // Opt in with am instrument -e rankLive true. Normal CI tests use MockWebServer.
        assumeTrue(InstrumentationRegistry.getArguments().getString("rankLive") == "true")
        val test = InstrumentationRegistry.getInstrumentation()
        val context = test.targetContext
        lateinit var activity: LandingActivity
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        val ready = CountDownLatch(1)
        val listener = ActivityLifecycleCallback { shown, stage ->
            if (stage == Stage.RESUMED && shown is LandingActivity) {
                activity = shown
                ready.countDown()
            }
        }
        test.runOnMainSync {
            monitor.addLifecycleCallback(listener)
            context.startActivity(Intent(context, LandingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        try {
            check(ready.await(10, TimeUnit.SECONDS))
        } finally {
            test.runOnMainSync { monitor.removeLifecycleCallback(listener) }
        }
        val host = NavHostFragment()
        test.runOnMainSync {
            val container = FrameLayout(activity).apply { id = View.generateViewId() }
            activity.setContentView(container)
            activity.supportFragmentManager.beginTransaction().replace(container.id, host).commitNow()
            val graph = host.navController.navInflater.inflate(R.navigation.nav_graph)
            // Mount the real Discover tab without requiring a signed-in HomeFragment.
            val home = graph.findNode(R.id.homeFragment) as FragmentNavigator.Destination
            home.setClassName(CenterFragment::class.java.name)
            host.navController.graph = graph
        }
        fun awaitRows(title: String, previous: Int = 0): Int {
            var count = 0
            repeat(90) {
                Thread.sleep(200)
                test.runOnMainSync {
                    val fragment = host.childFragmentManager.primaryNavigationFragment
                    if (fragment !is ShaftRankFragment ||
                        fragment.arguments?.getString("rank") != title.substringBefore(' ')
                    ) return@runOnMainSync
                    if (title.startsWith("PRIME detail") && fragment.arguments?.getString("primeKey") == null) return@runOnMainSync
                    val list = fragment.view?.findViewById<RecyclerView>(R.id.list_view) ?: return@runOnMainSync
                    if (title == "BOOKMARK novel" && list.findViewById<View>(R.id.novel_title) == null) return@runOnMainSync
                    if (list.childCount > 0) count = list.adapter?.itemCount ?: 0
                }
                if (count > previous) {
                    android.util.Log.i("RankSmoke", "$title rows=$count")
                    return count
                }
            }
            error("No rows for $title")
        }
        var category = 0
        fun openFromDiscover(rank: ShaftRank) {
            repeat(50) {
                var opened = false
                test.runOnMainSync {
                    val discover = host.childFragmentManager.primaryNavigationFragment as? CenterFragment
                    val section = discover?.view?.findViewById<View>(R.id.discover_ranks) ?: return@runOnMainSync
                    val binding = checkNotNull(DataBindingUtil.getBinding<ItemDiscoverRanksBinding>(section))
                    check(binding.categories.selectedTabPosition == category)
                    val shortcut = binding.shortcuts.children.filterIsInstance<TextView>().find { it.text == rank.title }
                    val target = when {
                        rank == ShaftRank.RECENT -> binding.hero
                        shortcut != null -> shortcut
                        else -> {
                            category = DiscoverRanksHolder.groups.values.indexOfFirst { group -> group.any { it.rank == rank } }
                            binding.categories.getTabAt(category)!!.select()
                            binding.entries.children.single { it.findViewById<TextView>(R.id.title).text == rank.title }
                        }
                    }
                    opened = target.performClick()
                }
                if (opened) return
                Thread.sleep(100)
            }
            error("Missing ${rank.title} on Discover")
        }
        try {
            openFromDiscover(ShaftRank.BOOKMARK)
            val first = awaitRows("BOOKMARK")
            test.runOnMainSync {
                val layout = host.requireView().findViewById<SmartRefreshLayout>(R.id.refresh_layout)
                check(layout.autoLoadMore())
            }
            awaitRows("BOOKMARK page 2", first)
            test.runOnMainSync {
                val tabs = host.childFragmentManager.primaryNavigationFragment!!.requireView().findViewById<TabLayout>(R.id.options)
                tabs.getTabAt(2)!!.select()
            }
            awaitRows("BOOKMARK novel")
            for (rank in ShaftRank.entries.drop(1)) {
                test.runOnMainSync { check(host.navController.popBackStack()) }
                openFromDiscover(rank)
                val count = awaitRows(rank.name)
                if (rank == ShaftRank.PRIME) {
                    check(count == 202)
                    test.runOnMainSync {
                        val list = host.childFragmentManager.primaryNavigationFragment!!.requireView()
                            .findViewById<RecyclerView>(R.id.list_view)
                        check(list.findViewHolderForAdapterPosition(0)!!.itemView.performClick())
                    }
                    val firstPage = awaitRows("PRIME detail")
                    test.runOnMainSync {
                        val layout = host.childFragmentManager.primaryNavigationFragment!!.requireView()
                            .findViewById<SmartRefreshLayout>(R.id.refresh_layout)
                        check(layout.autoLoadMore())
                    }
                    awaitRows("PRIME detail page 2", firstPage)
                    test.runOnMainSync { host.navController.popBackStack() }
                }
            }
        } finally {
            test.runOnMainSync { activity.finish() }
        }
    }
}
