# Preserve line numbers for Crashlytics / Play Console deobfuscation without leaking file paths.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Retrofit 2.9.0 supplemental rules for R8 full mode (backported from Retrofit 2.11+).
-if interface * { @retrofit2.http.* <methods>; }
-keep,allowobfuscation interface * extends <1>
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation
-if interface * { @retrofit2.http.* public *** *(...); }
-keep,allowoptimization,allowshrinking,allowobfuscation class <3>
-keep,allowobfuscation,allowshrinking class retrofit2.Response

# Gson 2.10.1 does not bundle consumer R8 rules (backported from Gson 2.11+).
-if class com.google.gson.reflect.TypeToken
-keep,allowobfuscation class com.google.gson.reflect.TypeToken
-keep,allowobfuscation class * extends com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowoptimization @com.google.gson.annotations.JsonAdapter class *
-keepclassmembers,allowobfuscation class * {
    @com.google.gson.annotations.Expose <fields>;
    @com.google.gson.annotations.JsonAdapter <fields>;
    @com.google.gson.annotations.Since <fields>;
    @com.google.gson.annotations.Until <fields>;
}
-keepclassmembers class * extends com.google.gson.TypeAdapter {
    <init>();
}
-keepclassmembers class * implements com.google.gson.TypeAdapterFactory {
    <init>();
}
-keepclassmembers class * implements com.google.gson.JsonSerializer {
    <init>();
}
-keepclassmembers class * implements com.google.gson.JsonDeserializer {
    <init>();
}
-if class *
-keepclasseswithmembers,allowobfuscation class <1> {
    @com.google.gson.annotations.SerializedName <fields>;
}
-if class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-keepclassmembers,allowobfuscation,allowoptimization class <1> {
    <init>();
}

# Project Gson DTOs without @SerializedName:
# Keep generic signatures (via -keep,allowobfuscation) and exact instance field names so Gson
# reflection works in R8 full mode, while still allowing class and method obfuscation.
-keep,allowobfuscation class ceui.lisa.slinky.models.**
-keepclassmembers class ceui.lisa.slinky.models.** {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.models.** {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.ui.settings.LocalSetting
-keepclassmembers class ceui.lisa.slinky.ui.settings.LocalSetting {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.ui.settings.LocalSetting {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.billing.PlanDto,
                             ceui.lisa.slinky.billing.QuotaRowDto,
                             ceui.lisa.slinky.billing.QuotaApiResponse,
                             ceui.lisa.slinky.billing.VerifyPurchaseResponseBody,
                             ceui.lisa.slinky.billing.BillingApiClient$*Body
-keepclassmembers class ceui.lisa.slinky.billing.PlanDto,
                        ceui.lisa.slinky.billing.QuotaRowDto,
                        ceui.lisa.slinky.billing.QuotaApiResponse,
                        ceui.lisa.slinky.billing.VerifyPurchaseResponseBody,
                        ceui.lisa.slinky.billing.BillingApiClient$*Body {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.billing.PlanDto,
                                         ceui.lisa.slinky.billing.QuotaRowDto,
                                         ceui.lisa.slinky.billing.QuotaApiResponse,
                                         ceui.lisa.slinky.billing.VerifyPurchaseResponseBody,
                                         ceui.lisa.slinky.billing.BillingApiClient$*Body {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.network.artist.ArtistHubStatsResponse,
                             ceui.lisa.slinky.network.artist.ArtistHubToolBucket,
                             ceui.lisa.slinky.network.artist.ArtistHubHotTag,
                             ceui.lisa.slinky.network.artist.ArtistHubDirectoryResponse,
                             ceui.lisa.slinky.network.artist.ArtistHubSearchResponse,
                             ceui.lisa.slinky.network.artist.ArtistHubItem,
                             ceui.lisa.slinky.network.artist.ArtistHubProfile,
                             ceui.lisa.slinky.network.artist.ArtistHubArtistStats
-keepclassmembers class ceui.lisa.slinky.network.artist.ArtistHubStatsResponse,
                        ceui.lisa.slinky.network.artist.ArtistHubToolBucket,
                        ceui.lisa.slinky.network.artist.ArtistHubHotTag,
                        ceui.lisa.slinky.network.artist.ArtistHubDirectoryResponse,
                        ceui.lisa.slinky.network.artist.ArtistHubSearchResponse,
                        ceui.lisa.slinky.network.artist.ArtistHubItem,
                        ceui.lisa.slinky.network.artist.ArtistHubProfile,
                        ceui.lisa.slinky.network.artist.ArtistHubArtistStats {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.network.artist.ArtistHubStatsResponse,
                                         ceui.lisa.slinky.network.artist.ArtistHubToolBucket,
                                         ceui.lisa.slinky.network.artist.ArtistHubHotTag,
                                         ceui.lisa.slinky.network.artist.ArtistHubDirectoryResponse,
                                         ceui.lisa.slinky.network.artist.ArtistHubSearchResponse,
                                         ceui.lisa.slinky.network.artist.ArtistHubItem,
                                         ceui.lisa.slinky.network.artist.ArtistHubProfile,
                                         ceui.lisa.slinky.network.artist.ArtistHubArtistStats {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.network.rank.RankPayload,
                             ceui.lisa.slinky.network.rank.RankPayload$*,
                             ceui.lisa.slinky.network.rank.PeriodOptions,
                             ceui.lisa.slinky.network.rank.Period,
                             ceui.lisa.slinky.network.rank.RankAuthApi$*,
                             ceui.lisa.slinky.network.rank.DiscoverRankCoversResponse,
                             ceui.lisa.slinky.network.rank.DiscoverRankCoverItem,
                             ceui.lisa.slinky.network.rank.RecentWorksCoverPayload,
                             ceui.lisa.slinky.network.rank.RecentWorkCoverItem
-keepclassmembers class ceui.lisa.slinky.network.rank.RankPayload,
                        ceui.lisa.slinky.network.rank.RankPayload$*,
                        ceui.lisa.slinky.network.rank.PeriodOptions,
                        ceui.lisa.slinky.network.rank.Period,
                        ceui.lisa.slinky.network.rank.RankAuthApi$*,
                        ceui.lisa.slinky.network.rank.DiscoverRankCoversResponse,
                        ceui.lisa.slinky.network.rank.DiscoverRankCoverItem,
                        ceui.lisa.slinky.network.rank.RecentWorksCoverPayload,
                        ceui.lisa.slinky.network.rank.RecentWorkCoverItem {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.network.rank.RankPayload,
                                         ceui.lisa.slinky.network.rank.RankPayload$*,
                                         ceui.lisa.slinky.network.rank.PeriodOptions,
                                         ceui.lisa.slinky.network.rank.Period,
                                         ceui.lisa.slinky.network.rank.RankAuthApi$*,
                                         ceui.lisa.slinky.network.rank.DiscoverRankCoversResponse,
                                         ceui.lisa.slinky.network.rank.DiscoverRankCoverItem,
                                         ceui.lisa.slinky.network.rank.RecentWorksCoverPayload,
                                         ceui.lisa.slinky.network.rank.RecentWorkCoverItem {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.network.search.LoanAccount,
                             ceui.lisa.slinky.network.search.LoanUser,
                             ceui.lisa.slinky.network.search.BorrowConfig,
                             ceui.lisa.slinky.network.search.SearchCacheStoreResponse,
                             ceui.lisa.slinky.network.search.SearchCacheLookup,
                             ceui.lisa.slinky.network.search.SearchCacheResponse,
                             ceui.lisa.slinky.network.search.BorrowReportOutbox$PendingReport,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchBody,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$OnlineBody,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$InvalidBody,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$SearchCacheStore,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$ReportAck,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$RateLimitBody,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$Quota,
                             ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchResponse
-keepclassmembers class ceui.lisa.slinky.network.search.LoanAccount,
                        ceui.lisa.slinky.network.search.LoanUser,
                        ceui.lisa.slinky.network.search.BorrowConfig,
                        ceui.lisa.slinky.network.search.SearchCacheStoreResponse,
                        ceui.lisa.slinky.network.search.SearchCacheLookup,
                        ceui.lisa.slinky.network.search.SearchCacheResponse,
                        ceui.lisa.slinky.network.search.BorrowReportOutbox$PendingReport,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchBody,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$OnlineBody,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$InvalidBody,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$SearchCacheStore,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$ReportAck,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$RateLimitBody,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$Quota,
                        ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchResponse {
    !static !transient <fields>;
}
-keepclassmembers,allowobfuscation class ceui.lisa.slinky.network.search.LoanAccount,
                                         ceui.lisa.slinky.network.search.LoanUser,
                                         ceui.lisa.slinky.network.search.BorrowConfig,
                                         ceui.lisa.slinky.network.search.SearchCacheStoreResponse,
                                         ceui.lisa.slinky.network.search.SearchCacheLookup,
                                         ceui.lisa.slinky.network.search.SearchCacheResponse,
                                         ceui.lisa.slinky.network.search.BorrowReportOutbox$PendingReport,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchBody,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$OnlineBody,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$InvalidBody,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$SearchCacheStore,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$ReportAck,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$RateLimitBody,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$Quota,
                                         ceui.lisa.slinky.network.search.PixshaftBorrowClient$DispatchResponse {
    <init>();
}

-keep,allowobfuscation class ceui.lisa.slinky.ui.PrimeEntry
-keepclassmembers class ceui.lisa.slinky.ui.PrimeEntry {
    !static !transient <fields>;
}

# AgentWeb optionally references Alipay and Downloader libraries that are not bundled.
-dontwarn com.alipay.sdk.app.H5PayCallback
-dontwarn com.alipay.sdk.app.PayTask
-dontwarn com.download.library.DownloadImpl
-dontwarn com.download.library.DownloadListenerAdapter
-dontwarn com.download.library.DownloadTask
-dontwarn com.download.library.ResourceRequest
