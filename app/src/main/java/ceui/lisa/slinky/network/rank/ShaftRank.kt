package ceui.lisa.slinky.network.rank

internal enum class RankTier { FREE, PRO, MAX }

private val workTypes = linkedMapOf("illust" to "插画", "manga" to "漫画", "novel" to "小说")

/** The first-party endpoints share several routes. Only the filter distinguishes those boards. */
internal enum class ShaftRank(
    val title: String,
    val endpoint: String,
    val tier: RankTier,
    val options: Map<String, String> = emptyMap(),
) {
    BOOKMARK("作品收藏榜", "most-bookmarked", RankTier.FREE, workTypes),
    RECENT("当前最热", "recent/works", RankTier.FREE, workTypes),
    TRENDING("本月收藏", "trending/works", RankTier.FREE, workTypes),
    PRIME("热度标签", "prime/tags", RankTier.FREE),
    VIEW("作品浏览榜", "most-viewed", RankTier.FREE, workTypes),
    ARTIST("画师总榜", "artists", RankTier.FREE),
    AI("AI 作品榜", "most-bookmarked", RankTier.FREE, workTypes - "novel"),
    YEAR("年代榜", "most-bookmarked", RankTier.MAX, workTypes),
    MONTH("月份新作榜", "most-bookmarked", RankTier.PRO, workTypes),
    UGOIRA("动图榜", "most-bookmarked", RankTier.PRO),
    LENGTH("长篇小说榜", "most-bookmarked", RankTier.PRO,
        mapOf("long" to "长篇", "medium" to "中篇", "short" to "短篇")),
    WALLPAPER("壁纸榜", "wallpapers", RankTier.PRO, mapOf("phone" to "手机", "desktop" to "桌面")),
    SERIES("系列榜", "series", RankTier.PRO, workTypes - "illust"),
    AVERAGE("画师均分榜", "artists", RankTier.MAX),
    TAG("标签榜", "tag-rank", RankTier.MAX),
    CONSISTENT("无废片画师榜", "consistent-artists", RankTier.MAX,
        mapOf("p50" to "中位数", "hit_rate" to "命中率", "p25" to "下四分位")),
    CONVERSION("一眼沦陷榜", "conversion-works", RankTier.MAX, mapOf("all" to "全部", "gem" to "遗珠")),
    SINGLE("精品单图完稿榜", "single-works", RankTier.MAX,
        mapOf("all" to "全部", "original" to "原创", "recent" to "近期")),
    GALLERY("神仙图集榜", "gallery-works", RankTier.MAX,
        mapOf("8p" to "8P+", "15p" to "15P+", "story" to "故事"));

    val usesCursor get() = when (this) {
        TAG, CONSISTENT, CONVERSION, SINGLE, GALLERY -> true
        else -> false
    }
    val hasPeriod get() = this == YEAR || this == MONTH
    val hotWorks get() = this == RECENT || this == TRENDING
    val defaultOption get() = options.keys.firstOrNull().orEmpty()
}

internal data class RankQuery(
    val rank: ShaftRank,
    val option: String = rank.defaultOption,
    val period: String? = null,
    val restrict: Int = 0,
    val primeKey: String? = null,
) {
    init {
        require(option in rank.options || (option.isEmpty() && rank.options.isEmpty()))
        require(restrict in 0..2)
        require(primeKey == null || (rank == ShaftRank.PRIME && primeKeyPattern.matches(primeKey)))
        if (rank == ShaftRank.RECENT) require(period in recentWindows)
    }

    val novel get() = rank == ShaftRank.LENGTH || option == "novel"
    val grid get() = when (rank) {
        ShaftRank.PRIME -> primeKey != null
        ShaftRank.ARTIST, ShaftRank.AVERAGE, ShaftRank.CONSISTENT, ShaftRank.SERIES, ShaftRank.TAG -> false
        else -> !novel
    }

    fun parameters(): Map<String, String> = buildMap {
        put("limit", if (rank.hotWorks) "60" else "30")
        if (rank.usesCursor) put("r18", restrict.toString()) else put("offset", "0")
        when (rank) {
            ShaftRank.RECENT -> {
                put("type", option)
                period?.let { put("window", it) }
            }
            ShaftRank.TRENDING -> {
                put("type", option)
                // Shaft's 本月收藏 detail screen uses the weekly bookmark snapshot.
                put("window", "week")
                put("sort", "bookmark")
                put("include_meta", "1")
            }
            ShaftRank.PRIME -> Unit
            ShaftRank.BOOKMARK, ShaftRank.VIEW, ShaftRank.SERIES -> put("type", option)
            ShaftRank.ARTIST -> put("sort", "total")
            ShaftRank.AVERAGE -> put("sort", "avg")
            ShaftRank.AI -> {
                put("type", option)
                put("ai", "only")
            }
            ShaftRank.YEAR, ShaftRank.MONTH -> {
                put("type", option)
                put(if (rank == ShaftRank.YEAR) "year" else "month", requireNotNull(period))
            }
            ShaftRank.UGOIRA -> {
                put("type", "illust")
                put("tag", "うごイラ")
            }
            ShaftRank.LENGTH -> {
                put("type", "novel")
                put("length", option)
            }
            ShaftRank.WALLPAPER -> put("screen", option)
            ShaftRank.TAG -> Unit
            ShaftRank.CONSISTENT -> {
                put("kind", "illust")
                put("min_works", "20")
                put("sort", option)
            }
            ShaftRank.CONVERSION, ShaftRank.SINGLE -> put("scope", option)
            ShaftRank.GALLERY -> put("tier", option)
        }
    }

    companion object {
        val primeKeyPattern = Regex("[0-9a-f]{64}")
        val recentWindows = linkedMapOf(null to "实时", "day" to "日榜", "week" to "周榜", "month" to "月榜")
    }
}
