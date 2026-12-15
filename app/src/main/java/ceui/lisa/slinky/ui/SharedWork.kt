package ceui.lisa.slinky.ui

import ceui.lisa.slinky.models.Illust
import ceui.lisa.slinky.models.Novel
import ceui.lisa.slinky.models.User
import ceui.lisa.slinky.network.ObjectPool

// Search cache and first-party boards can contain a different viewer's flags.
internal fun User.withViewerState(): User = copy(is_followed = ObjectPool.get<User>(id).value?.is_followed)

internal fun Illust.withViewerState(): Illust {
    val current = ObjectPool.get<Illust>(id).value
    return copy(is_bookmarked = current?.is_bookmarked, is_muted = current?.is_muted, user = user?.withViewerState())
}

internal fun Novel.withViewerState(): Novel {
    val current = ObjectPool.get<Novel>(id).value
    return copy(is_bookmarked = current?.is_bookmarked, is_muted = current?.is_muted, user = user?.withViewerState())
}

internal fun Illust.isPublicSearchResult(): Boolean = visible != false && (restrict ?: 0) == 0

internal fun Novel.isPublicSearchResult(): Boolean =
    visible != false && is_mypixiv_only != true && (restrict ?: 0) == 0
