package icu.nullptr.hidemyapplist.util

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.drawable.toDrawable
import icu.nullptr.hidemyapplist.MyApp.Companion.hmaApp
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.service.ConfigManager
import icu.nullptr.hidemyapplist.service.PrefManager
import icu.nullptr.hidemyapplist.service.ServiceClient
import icu.nullptr.hidemyapplist.ui.util.ThemeUtils.asDrawable
import icu.nullptr.hidemyapplist.ui.util.asComponentName
import icu.nullptr.hidemyapplist.ui.util.get
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.zhanghai.android.appiconloader.AppIconLoader
import org.frknkrc44.hma_oss.BuildConfig
import org.frknkrc44.hma_oss.R
import java.text.Collator
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object PackageHelper {
    const val TAG = "PackageHelper"

    private val workerCount = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
    private val preloadWorkerCount = workerCount.coerceAtMost(2)
    private val iconPoolSize = 4

    private val visibleIconExecutor by lazy {
        val threadId = AtomicInteger(1)
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "HMA-VisibleIcon-${threadId.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY
            }
        }
    }

    private val preloadIconExecutor by lazy {
        val threadId = AtomicInteger(1)
        Executors.newFixedThreadPool(preloadWorkerCount) { runnable ->
            Thread(runnable, "HMA-PreloadIcon-${threadId.getAndIncrement()}").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 2
            }
        }
    }

    private val iconLoaderPool = ArrayBlockingQueue<AppIconLoader>(iconPoolSize)

    private fun borrowIconLoader(): AppIconLoader =
        iconLoaderPool.poll() ?: run {
            val iconSize = hmaApp.resources.getDimensionPixelSize(R.dimen.app_icon_size)
            AppIconLoader(iconSize, false, hmaApp)
        }

    private class LocaleCollator(val locale: Locale, val collator: Collator)

    private val collatorLocal = ThreadLocal<LocaleCollator>()

    private fun getCollator(): Collator {
        val locale = Locale.getDefault()
        val existing = collatorLocal.get()
        if (existing != null && existing.locale == locale) {
            return existing.collator
        }
        return Collator.getInstance(locale).also {
            collatorLocal.set(LocaleCollator(locale, it))
        }
    }

    class PackageCache(
        val info: PackageInfo,
        val label: String,
        @Volatile var icon: Drawable? = null,
        val userId: Int,
        val normalizedLabel: String = label.lowercase(Locale.getDefault()),
    )

    object Comparators {
        val byLabel = Comparator<String> { o1, o2 ->
            try {
                val n1 = loadNormalizedLabel(o1)
                val n2 = loadNormalizedLabel(o2)
                getCollator().compare(n1, n2)
            } catch (_: Throwable) {
                byPackageName.compare(o1, o2)
            }
        }
        val byPackageName = Comparator<String> { o1, o2 ->
            val n1 = o1.lowercase(Locale.getDefault())
            val n2 = o2.lowercase(Locale.getDefault())
            getCollator().compare(n1, n2)
        }
        val byInstallTime = Comparator<String> { o1, o2 ->
            try {
                val n1 = loadPackageInfo(o1).firstInstallTime
                val n2 = loadPackageInfo(o2).firstInstallTime
                n2.compareTo(n1)
            } catch (_: Throwable) {
                byPackageName.compare(o1, o2)
            }
        }
        val byUpdateTime = Comparator<String> { o1, o2 ->
            try {
                val n1 = loadPackageInfo(o1).lastUpdateTime
                val n2 = loadPackageInfo(o2).lastUpdateTime
                n2.compareTo(n1)
            } catch (_: Throwable) {
                byPackageName.compare(o1, o2)
            }
        }
    }

    private val packageCache = MutableSharedFlow<Map<String, PackageCache>>(replay = 1)
    @Volatile
    private var cachedMap: Map<String, PackageCache> = emptyMap()
    private val refreshGeneration = AtomicLong(0L)
    private val pendingFinishCallbacks = ConcurrentLinkedQueue<(Throwable?) -> Unit>()
    val appList = MutableSharedFlow<List<String>>(replay = 1)

    val isRefreshing = MutableSharedFlow<Boolean>(replay = 1)

    val refreshing get() = isRefreshing.replayCache.isEmpty() || isRefreshing.get()

    init {
        invalidateCache()
    }

    fun warmUp() {
        // Accessing PackageHelper triggers object initialization and starts background refresh once.
    }

    private fun <T> splitIntoChunks(items: List<T>, maxChunks: Int): List<List<T>> {
        if (items.isEmpty()) return emptyList()
        val chunkSize = (items.size + maxChunks - 1) / maxChunks
        return items.chunked(chunkSize)
    }

    fun invalidateCache(
        onFinished: ((Throwable?) -> Unit)? = null
    ) {
        if (onFinished != null) {
            pendingFinishCallbacks.add(onFinished)
        }
        val gen = refreshGeneration.incrementAndGet()
        hmaApp.globalScope.launch(Dispatchers.IO) {
            var failure: Throwable? = null
            try {
                if (gen == refreshGeneration.get()) {
                    isRefreshing.emit(true)
                }

                val pm = hmaApp.packageManager
                val um = hmaApp.getSystemService(Context.USER_SERVICE) as UserManager
                val profiles = um.userProfiles
                val locale = Locale.getDefault()
                val useWorkaround = ConfigManager.packageQueryWorkaround

                val cache = loadPackageMetadataParallel(pm, profiles, locale, useWorkaround)

                if (gen == refreshGeneration.get()) {
                    cachedMap = cache
                    packageCache.emit(cache)
                    appList.emit(cache.keys.toList())
                    preloadIconsInBackground(cache, gen)
                }
            } catch (t: Throwable) {
                failure = t
                ServiceClient.log(Log.ERROR, TAG, t.stackTraceToString())
            } finally {
                if (gen == refreshGeneration.get()) {
                    isRefreshing.emit(false)
                    drainFinishCallbacks(failure)
                }
            }
        }
    }

    private fun drainFinishCallbacks(failure: Throwable?) {
        while (true) {
            val cb = pendingFinishCallbacks.poll() ?: break
            cb(failure)
        }
    }

    private suspend fun loadPackageMetadataParallel(
        pm: PackageManager,
        profiles: List<UserHandle>,
        locale: Locale,
        useWorkaround: Boolean,
    ): Map<String, PackageCache> = coroutineScope {
        val rawEntries = mutableListOf<Pair<PackageInfo, Int>>()
        val seenPackages = HashSet<String>()

        for (userProfile in profiles) {
            val userId = userProfile.hashCode()
            val packages = if (useWorkaround) {
                val names = ServiceClient.getPackageNames(userId)?.toList().orEmpty()
                fetchPackageInfosParallel(names, userId)
            } else {
                getInstalledPackagesAsUserParallel(pm, userId)
            }

            for (packageInfo in packages) {
                val pkgName = packageInfo.packageName
                if (pkgName in Constants.packagesShouldNotHide) continue
                if (packageInfo.applicationInfo == null) continue
                if (seenPackages.add(pkgName)) {
                    rawEntries.add(packageInfo to userId)
                }
            }
        }

        val chunks = splitIntoChunks(rawEntries, workerCount)
        val builtLists = chunks.map { chunk ->
            async(Dispatchers.IO) {
                chunk.mapNotNull { (packageInfo, userId) ->
                    val appInfo = packageInfo.applicationInfo ?: return@mapNotNull null
                    val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                        .getOrDefault(packageInfo.packageName)
                    packageInfo.packageName to PackageCache(
                        info = packageInfo,
                        label = label,
                        icon = null,
                        userId = userId,
                        normalizedLabel = label.lowercase(locale),
                    )
                }
            }
        }.awaitAll()

        LinkedHashMap<String, PackageCache>(rawEntries.size).apply {
            for (list in builtLists) {
                for ((pkgName, entry) in list) {
                    put(pkgName, entry)
                }
            }
        }
    }

    private suspend fun fetchPackageInfosParallel(
        packageNames: List<String>,
        userId: Int,
    ): List<PackageInfo> = coroutineScope {
        if (packageNames.isEmpty()) return@coroutineScope emptyList()
        splitIntoChunks(packageNames, workerCount).map { chunk ->
            async(Dispatchers.IO) {
                chunk.mapNotNull { pkgName ->
                    if (pkgName in Constants.packagesShouldNotHide) return@mapNotNull null
                    runCatching { ServiceClient.getPackageInfo(pkgName, userId) }.getOrNull()
                }
            }
        }.awaitAll().flatten()
    }

    private suspend fun getInstalledPackagesAsUserParallel(
        pm: PackageManager,
        userId: Int,
    ): List<PackageInfo> {
        return if (userId == 0) {
            pm.getInstalledPackages(0)
        } else {
            val packages = ServiceClient.getPackageNames(userId)?.toList().orEmpty()
            fetchPackageInfosParallel(packages, userId)
        }
    }

    private fun preloadIconsInBackground(cache: Map<String, PackageCache>, gen: Long) {
        val entries = cache.values.toList()
        if (entries.isEmpty()) return
        for (chunk in splitIntoChunks(entries, preloadWorkerCount)) {
            preloadIconExecutor.execute {
                for (entry in chunk) {
                    if (cachedMap !== cache || gen != refreshGeneration.get()) return@execute
                    if (entry.icon != null) continue
                    val appInfo = entry.info.applicationInfo ?: continue
                    entry.icon = loadAppIconFromAppInfo(appInfo)
                }
            }
        }
    }

    suspend fun sortList(firstComparator: Comparator<String>) {
        val gen = refreshGeneration.get()
        val sourceList = appList.first()
        val sorted = withContext(Dispatchers.Default) {
            var comparator = when (PrefManager.appFilter_sortMethod) {
                PrefManager.SortMethod.BY_LABEL -> Comparators.byLabel
                PrefManager.SortMethod.BY_PACKAGE_NAME -> Comparators.byPackageName
                PrefManager.SortMethod.BY_INSTALL_TIME -> Comparators.byInstallTime
                PrefManager.SortMethod.BY_UPDATE_TIME -> Comparators.byUpdateTime
            }
            if (PrefManager.appFilter_reverseOrder) comparator = comparator.reversed()
            sourceList.sortedWith(firstComparator.then(comparator))
        }
        if (gen == refreshGeneration.get()) {
            appList.emit(sorted)
        }
    }

    private suspend fun getCacheNoThrow() = try {
        packageCache.first()
    } catch (_: Throwable) {
        mapOf()
    }

    private fun getCacheSnapshot(): Map<String, PackageCache> {
        val current = cachedMap
        return if (current.isNotEmpty()) current else runBlocking { getCacheNoThrow() }
    }

    fun exists(packageName: String): Boolean = getCacheSnapshot().containsKey(packageName)

    fun loadPackageInfo(packageName: String): PackageInfo = getCacheSnapshot()[packageName]!!.info

    fun loadAppLabel(packageName: String): String = getCacheSnapshot()[packageName]?.label ?: packageName

    fun loadNormalizedLabel(packageName: String): String =
        getCacheSnapshot()[packageName]?.normalizedLabel ?: packageName.lowercase(Locale.getDefault())

    fun getCachedIcon(packageName: String): Drawable? = cachedMap[packageName]?.icon

    fun loadAppIcon(packageName: String): Drawable {
        val entry = getCacheSnapshot()[packageName] ?: return defaultAppIcon()
        entry.icon?.let { return it }
        val appInfo = entry.info.applicationInfo ?: return defaultAppIcon()
        return loadAppIconFromAppInfo(appInfo).also { entry.icon = it }
    }

    fun loadAppIconAsync(packageName: String, onLoaded: (Drawable) -> Unit) {
        val existingEntry = cachedMap[packageName]
        val existingIcon = existingEntry?.icon
        if (existingIcon != null) {
            onLoaded(existingIcon)
            return
        }
        visibleIconExecutor.execute {
            val entry = existingEntry ?: cachedMap[packageName]
            val drawable = entry?.let {
                it.icon ?: it.info.applicationInfo?.let { appInfo ->
                    loadAppIconFromAppInfo(appInfo).also { loaded -> it.icon = loaded }
                }
            } ?: defaultAppIcon()
            hmaApp.globalScope.launch(Dispatchers.Main) {
                onLoaded(drawable)
            }
        }
    }

    fun loadUserId(packageName: String): Int = getCacheSnapshot()[packageName]?.userId ?: 0

    fun isSystem(packageName: String): Boolean =
        getCacheSnapshot()[packageName]?.info?.applicationInfo?.flags?.and(ApplicationInfo.FLAG_SYSTEM) != 0

    private fun defaultAppIcon(): Drawable =
        android.R.drawable.sym_def_app_icon.asDrawable(hmaApp)

    fun loadAppIconFromAppInfo(appInfo: ApplicationInfo): Drawable {
        return if (appInfo.packageName == BuildConfig.APPLICATION_ID) {
            val activityName = findEnabledAppComponent(hmaApp)
            if (activityName == null) {
                R.mipmap.ic_launcher.asDrawable(hmaApp)
            } else {
                hmaApp.packageManager.getActivityIcon(activityName)
            }
        } else {
            try {
                val loader = borrowIconLoader()
                try {
                    loader.loadIcon(appInfo).toDrawable(hmaApp.resources)
                } finally {
                    iconLoaderPool.offer(loader)
                }
            } catch (e: Throwable) {
                ServiceClient.log(Log.ERROR, TAG, e.stackTraceToString())

                try {
                    appInfo.loadIcon(hmaApp.packageManager)
                } catch (x: Throwable) {
                    ServiceClient.log(Log.ERROR, TAG, x.stackTraceToString())

                    return ResourcesCompat.getDrawable(
                        hmaApp.resources,
                        android.R.drawable.sym_def_app_icon,
                        hmaApp.theme,
                    )!!
                }
            }
        }
    }

    fun findEnabledAppComponent(context: Context): ComponentName? {
        with (context.packageManager) {
            val pkgInfo = getPackageInfo(BuildConfig.APPLICATION_ID, PackageManager.GET_ACTIVITIES)!!

            return pkgInfo.activities?.firstOrNull { it.targetActivity != null }?.asComponentName()
        }
    }

    fun getInstalledPackagesAsUser(pm: PackageManager, userId: Int): List<PackageInfo> {
        return if (userId == 0) {
            pm.getInstalledPackages(0)
        } else {
            val packages = ServiceClient.getPackageNames(userId) ?: arrayOf<String>()
            packages.mapNotNull { runCatching { ServiceClient.getPackageInfo(it, userId) }.getOrNull() }
        }
    }
}
