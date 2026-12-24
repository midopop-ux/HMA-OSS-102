package icu.nullptr.hidemyapplist.xposed

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.UserHandle
import android.provider.Settings
import android.util.Log
import icu.nullptr.hidemyapplist.xposed.isStatic
import icu.nullptr.hidemyapplist.common.removeIf
import icu.nullptr.hidemyapplist.common.AppPresets
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.common.Constants.PARCEL_TYPE_CONFIG
import icu.nullptr.hidemyapplist.common.Constants.PARCEL_TYPE_LOG
import icu.nullptr.hidemyapplist.xposed.hook.UsageStatsHook
import icu.nullptr.hidemyapplist.xposed.hook.BroadcastHook
import icu.nullptr.hidemyapplist.common.FilterHolder
import icu.nullptr.hidemyapplist.common.IHMAService
import icu.nullptr.hidemyapplist.common.JsonConfig
import icu.nullptr.hidemyapplist.common.PresetCache
import icu.nullptr.hidemyapplist.common.RiskyPackageUtils.appHasGMSConnection
import icu.nullptr.hidemyapplist.common.SettingsPresets
import icu.nullptr.hidemyapplist.common.Utils.binderLocalScope
import icu.nullptr.hidemyapplist.common.Utils.generateRandomString
import icu.nullptr.hidemyapplist.common.Utils.getInstalledApplicationsCompat
import icu.nullptr.hidemyapplist.common.Utils.getPackageInfoCompat
import icu.nullptr.hidemyapplist.common.Utils.getPackageUidCompat
import icu.nullptr.hidemyapplist.common.app_presets.DetectorAppsPreset
import icu.nullptr.hidemyapplist.common.settings_presets.ReplacementItem
import icu.nullptr.hidemyapplist.xposed.Logcat.logD
import icu.nullptr.hidemyapplist.xposed.Logcat.logE
import icu.nullptr.hidemyapplist.xposed.Logcat.logI
import icu.nullptr.hidemyapplist.xposed.Logcat.logW
import icu.nullptr.hidemyapplist.xposed.Logcat.logWithLevel
import icu.nullptr.hidemyapplist.xposed.hook.AccessibilityHook
import icu.nullptr.hidemyapplist.xposed.hook.ActivityHook
import icu.nullptr.hidemyapplist.xposed.hook.AppDataIsolationHook
import icu.nullptr.hidemyapplist.xposed.hook.ContentProviderHook
import icu.nullptr.hidemyapplist.xposed.hook.IFrameworkHook
import icu.nullptr.hidemyapplist.xposed.hook.ImmHook
import icu.nullptr.hidemyapplist.xposed.hook.PlatformCompatHook
import icu.nullptr.hidemyapplist.xposed.hook.PmsHookTarget29
import icu.nullptr.hidemyapplist.xposed.hook.PmsHookTarget30
import icu.nullptr.hidemyapplist.xposed.hook.PmsHookTarget31
import icu.nullptr.hidemyapplist.xposed.hook.PmsHookTarget33
import icu.nullptr.hidemyapplist.xposed.hook.PmsHookTarget34
import icu.nullptr.hidemyapplist.xposed.hook.PmsPackageEventsHook
import icu.nullptr.hidemyapplist.xposed.hook.ZygoteHook
import org.frknkrc44.hma_oss.common.BuildConfig
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.UserManagerApis
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class HMAService(val pms: IPackageManager, val pmn: Any?) : IHMAService.Stub() {

    companion object {
        private const val TAG = "HMA-Service"
        var instance: HMAService? = null
    }

    @Volatile
    var logcatAvailable = false

    private lateinit var dataDir: String
    private lateinit var configFile: File
    private lateinit var presetCacheFile: File
    private lateinit var filterCountFile: File
    private lateinit var logFile: File
    private lateinit var oldLogFile: File

    private val configLock = Any()
    private val loggerLock = Any()
    private val presetSyncLock = Any()
    val systemApps = mutableSetOf<String>()
    private val frameworkHooks = mutableSetOf<IFrameworkHook>()
    val executor: ExecutorService = Executors.newSingleThreadExecutor()
    private val uidHideCache = ConcurrentHashMap<Int, Pair<String, MutableSet<String>>>()
    private val cachedAppSignatures: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val configGeneration = AtomicLong(0L)

    val currentConfigGeneration: Long
        get() = configGeneration.get()

    @Volatile
    var config = JsonConfig().apply { detailLog = true }
        private set

    var filterHolder = FilterHolder()
        private set

    val totalFilterCount: Int get() = runCatching { filterHolder.totalCount }.getOrElse { 1 }

    init {
        searchDataDir()
        instance = this
        loadFilterCount()
        loadConfig()
        installHooks()
        logI(TAG) { "HMA service initialized" }

        AppPresets.instance.loggerFunction = { level, msg ->
            logWithLevel(level, "AppPresets") { msg }
        }

        thread {
            loadOrReloadPresets()
        }
    }

    private fun searchDataDir() {
        File("/data/system").list()?.forEach {
            if (it.startsWith("hide_my_applist")) {
                if (!this::dataDir.isInitialized) {
                    val newDir = File("/data/misc/$it")
                    File("/data/system/$it").renameTo(newDir)
                    dataDir = newDir.path
                } else {
                    File("/data/system/$it").deleteRecursively()
                }
            }
        }
        File("/data/misc").list()?.forEach {
            if (it.startsWith("hide_my_applist")) {
                if (!this::dataDir.isInitialized) {
                    dataDir = "/data/misc/$it"
                } else if (dataDir != "/data/misc/$it") {
                    File("/data/misc/$it").deleteRecursively()
                }
            }
        }
        if (!this::dataDir.isInitialized) {
            dataDir = "/data/misc/hide_my_applist_" + generateRandomString(16)
        }

        File("$dataDir/log").mkdirs()
        configFile = File("$dataDir/config.json")
        presetCacheFile = File("$dataDir/preset_cache.json")
        filterCountFile = File("$dataDir/filter_count.json")
        logFile = File("$dataDir/log/runtime.log")
        oldLogFile = File("$dataDir/log/old.log")
        logFile.renameTo(oldLogFile)
        logFile.createNewFile()

        logcatAvailable = true
        logI(TAG) { "Data dir: $dataDir" }
    }

    private fun loadConfig() {
        // remove the old filter count
        File("$dataDir/filter_count").also {
            runCatching {
                if (it.exists()) it.delete()
            }.onFailure { e ->
                logW(TAG, e) { "Failed to delete filter count, skip it" }
            }
        }

        if (!configFile.exists()) {
            logI(TAG) { "Config file not found" }
            return
        }
        val loading = runCatching {
            val json = configFile.readText()
            JsonConfig.parse(json)
        }.getOrElse {
            logE(TAG, it) { "Failed to parse config.json" }
            return
        }
        if (loading.configVersion != BuildConfig.CONFIG_VERSION) {
            logW(TAG) { "Config version mismatch, need to reload" }
            return
        }
        cleanRemnants(loading)
        config = loading
        logI(TAG) { "Config loaded" }
    }

    private fun loadFilterCount() {
        if (!filterCountFile.exists()) {
            logI(TAG) { "Filter count file not found" }
            return
        }
        val loading = runCatching {
            val json = filterCountFile.readText()
            FilterHolder.parse(json)
        }.getOrElse {
            logE(TAG, it) { "Failed to parse filter_count.json" }
            return
        }
        filterHolder = loading
        logI(TAG) { "Filter counts loaded" }
    }

    private fun cleanRemnants(config: JsonConfig) {
        for (app in config.scope.values) {
            app.applyTemplates.removeIf { !config.templates.containsKey(it) }
            app.applyPresets.removeIf { !AppPresets.instance.presetNames.contains(it) }
            app.applySettingTemplates.removeIf { !config.settingsTemplates.containsKey(it) }
            app.applySettingsPresets.removeIf { !SettingsPresets.instance.presetNames.contains(it) }
        }
    }

    private fun installHooks() {
        getInstalledApplicationsCompat(pms, PackageManager.MATCH_ALL.toLong(), 0)
            .mapNotNullTo(systemApps) { appInfo ->
                val isSystemApp = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0 ||
                        appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0

                if (isSystemApp) appInfo.packageName else null
            }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            frameworkHooks.add(PmsHookTarget34(this))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            frameworkHooks.add(PmsHookTarget33(this))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            frameworkHooks.add(PmsHookTarget31(this))
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            frameworkHooks.add(PmsHookTarget30(this))
        } else {
            frameworkHooks.add(PmsHookTarget29(this))
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            frameworkHooks.add(PlatformCompatHook(this))
            frameworkHooks.add(AppDataIsolationHook(this))
        }

        frameworkHooks.add(ActivityHook(this))
        frameworkHooks.add(PmsPackageEventsHook(this))
        frameworkHooks.add(AccessibilityHook(this))
        frameworkHooks.add(ContentProviderHook(this))
        frameworkHooks.add(ImmHook(this))
        frameworkHooks.add(ZygoteHook(this))
        frameworkHooks.add(UsageStatsHook(this))
        frameworkHooks.add(BroadcastHook(this))

        frameworkHooks.forEach(IFrameworkHook::load)
        logI(TAG) { "Hooks installed" }
    }

    fun increasePMFilterCount(callingUid: Int?, amount: Int = 1) = increaseFilterCount(
        callingUid, amount, FilterHolder.FilterType.PACKAGE_MANAGER
    )

    fun increasePMFilterCount(caller: String?, amount: Int = 1) = increaseFilterCount(
        caller, amount, FilterHolder.FilterType.PACKAGE_MANAGER
    )

    fun increaseALFilterCount(callingUid: Int?, amount: Int = 1) = increaseFilterCount(
        callingUid, amount, FilterHolder.FilterType.ACTIVITY_LAUNCH
    )

    fun increaseALFilterCount(caller: String?, amount: Int = 1) = increaseFilterCount(
        caller, amount, FilterHolder.FilterType.ACTIVITY_LAUNCH
    )

    fun increaseInstallerFilterCount(caller: String?, amount: Int = 1) = increaseFilterCount(
        caller, amount, FilterHolder.FilterType.INSTALLER
    )

    fun increaseSettingsFilterCount(caller: String?, amount: Int = 1) = increaseFilterCount(
        caller, amount, FilterHolder.FilterType.SETTINGS
    )

    fun increaseOthersFilterCount(caller: String?, amount: Int = 1) = increaseFilterCount(
        caller, amount, FilterHolder.FilterType.OTHERS
    )

    fun increaseFilterCount(uid: Int?, amount: Int = 1, filterType: FilterHolder.FilterType) {
        if (uid == null || amount < 1) return

        val caller = uidHideCache[uid]?.first
        if (caller == null) return

        return increaseFilterCount(caller, amount, filterType)
    }

    fun increaseFilterCount(caller: String?, amount: Int = 1, filterType: FilterHolder.FilterType) {
        if (caller == null || amount < 1) return

        synchronized(configLock) {
            if (!filterHolder.filterCounts.containsKey(caller)) {
                filterHolder.filterCounts[caller] = FilterHolder.FilterCount()
            }

            val filterCount = filterHolder.filterCounts[caller]!!
            when (filterType) {
                FilterHolder.FilterType.PACKAGE_MANAGER -> filterCount.packageManagerCount += amount
                FilterHolder.FilterType.ACTIVITY_LAUNCH -> filterCount.activityLaunchCount += amount
                FilterHolder.FilterType.INSTALLER -> filterCount.installerCount += amount
                FilterHolder.FilterType.SETTINGS -> filterCount.settingsCount += amount
                FilterHolder.FilterType.OTHERS -> filterCount.othersCount += amount
            }
        }

        writeFilterCount()
    }

    fun isHookEnabled(packageName: String?) = config.scope.containsKey(packageName)

    fun isAppDataIsolationExcluded(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false

        return config.scope[packageName]?.excludeVoldIsolation ?: false
    }

    fun getSpoofedSetting(caller: String?, name: String?, database: String): ReplacementItem? {
        if (caller == null || name == null) return null

        val templates = getEnabledSettingsTemplates(caller)
        val replacement = config.settingsTemplates.firstNotNullOfOrNull { (key, value) ->
            if (key in templates) value.settingsList.firstOrNull { it.name == name } else null
        }
        if (replacement != null) return replacement

        val presets = getEnabledSettingsPresets(caller)
        if (presets.isNotEmpty()) {
            for (presetName in presets) {
                val preset = SettingsPresets.instance.getPresetByName(presetName)
                val replacement = preset?.getSpoofedValue(name)
                if (replacement?.database == database) return replacement
            }
        }

        return null
    }

    fun getEnabledSettingsTemplates(caller: String?): Set<String> {
        if (caller == null) return setOf()
        return config.scope[caller]?.applySettingTemplates ?: return setOf()
    }

    fun getEnabledSettingsPresets(caller: String?): Set<String> {
        if (caller == null) return setOf()
        return config.scope[caller]?.applySettingsPresets ?: return setOf()
    }

    fun isAppInGMSIgnoredPackages(caller: String, query: String) =
        (caller in Constants.gmsPackages) && appHasGMSConnection(query)

    fun shouldHideFromUid(uid: Int, query: String?): Boolean? {
        if (query == null) return null

        return uidHideCache[uid]?.second?.contains(query) == true
    }

    fun putShouldHideUidCache(
        uid: Int,
        caller: String,
        query: String,
        expectedConfigGen: Long = configGeneration.get(),
    ) {
        if (expectedConfigGen != configGeneration.get()) return
        val entry = uidHideCache.getOrPut(uid) {
            caller to ConcurrentHashMap.newKeySet()
        }
        entry.second.add(query)
        if (expectedConfigGen != configGeneration.get()) {
            uidHideCache.remove(uid, entry)
        }
    }

    fun shouldHide(caller: String?, query: String?): Boolean {
        if (caller == null || query == null) return false
        if (caller == BuildConfig.APP_PACKAGE_NAME) return false
        if (caller in Constants.packagesShouldNotHide || query in Constants.packagesShouldNotHide) return false
        if (caller == query) return false
        val appConfig = config.scope[caller] ?: return false

        if (query in appConfig.extraAppList) return !appConfig.useWhitelist
        if (query in appConfig.extraOppositeAppList) return appConfig.useWhitelist

        for (tplName in appConfig.applyTemplates) {
            val tpl = config.templates[tplName] ?: continue
            if (query in tpl.appList) {
                if (isAppInGMSIgnoredPackages(caller, query)) return false

                return !appConfig.useWhitelist
            }
        }

        for (presetName in appConfig.applyPresets) {
            val preset = AppPresets.instance.getPresetByName(presetName) ?: continue

            if (preset.containsPackage(query)) {
                // Do not hide detector apps from Play Store if they are connected to GMS
                val overriddenCaller = if (presetName == DetectorAppsPreset.NAME && caller == Constants.VENDING_PACKAGE_NAME) {
                    Constants.GMS_PACKAGE_NAME
                } else {
                    caller
                }

                return !isAppInGMSIgnoredPackages(overriddenCaller, query)
            }
        }

        if (appConfig.useWhitelist && appConfig.excludeSystemApps && query in systemApps) return false

        return appConfig.useWhitelist
    }

    fun getRestrictedZygotePermissions(caller: String?) =
        config.scope[caller]?.restrictedZygotePermissions

    fun shouldHideActivityLaunch(caller: String?, query: String?): Boolean {
        val appConfig = config.scope[caller]
        if (appConfig != null && shouldHide(caller, query)) {
            return if (appConfig.invertActivityLaunchProtection) {
                config.disableActivityLaunchProtection
            } else {
                !config.disableActivityLaunchProtection
            }
        }

        return false
    }

    fun shouldHideInstallationSource(caller: String?, query: String?, callingHandle: UserHandle): Int {
        if (caller == null || query == null) return Constants.FAKE_INSTALLATION_SOURCE_DISABLED
        if (caller == BuildConfig.APP_PACKAGE_NAME) return Constants.FAKE_INSTALLATION_SOURCE_DISABLED
        val appConfig = config.scope[caller] ?: return Constants.FAKE_INSTALLATION_SOURCE_DISABLED
        if (!appConfig.hideInstallationSource) return Constants.FAKE_INSTALLATION_SOURCE_DISABLED
        logD(TAG) { "@shouldHideInstallationSource $caller: $query" }
        if (caller == query && appConfig.excludeTargetInstallationSource) return Constants.FAKE_INSTALLATION_SOURCE_DISABLED

        try {
            val uid = getPackageUidCompat(pms, query, 0L, callingHandle.hashCode())
            logD(TAG) { "@shouldHideInstallationSource UID for $caller, ${callingHandle.hashCode()}: $query, $uid" }
            if (uid < 0) return Constants.FAKE_INSTALLATION_SOURCE_DISABLED // invalid package installation source request
        } catch (e: Throwable) {
            logD(TAG, e) { "@shouldHideInstallationSource UID error for $caller, ${callingHandle.hashCode()}" }
            return Constants.FAKE_INSTALLATION_SOURCE_DISABLED
        }

        return if (query in systemApps) {
            if (appConfig.hideSystemInstallationSource) {
                Constants.FAKE_INSTALLATION_SOURCE_SYSTEM
            } else {
                Constants.FAKE_INSTALLATION_SOURCE_DISABLED
            }
        } else {
            Constants.FAKE_INSTALLATION_SOURCE_USER
        }
    }

    override fun stopService(cleanEnv: Boolean) {
        logI(TAG) { "Stop service" }
        synchronized(loggerLock) {
            logcatAvailable = false
        }
        synchronized(configLock) {
            frameworkHooks.forEach(IFrameworkHook::unload)
            frameworkHooks.clear()
            if (cleanEnv) {
                logI(TAG) { "Clean runtime environment" }
                File(dataDir).deleteRecursively()
                return
            }
        }
        instance = null
    }

    fun addLog(parsedMsg: String) {
        synchronized(loggerLock) {
            if (!logcatAvailable) return
            if (logFile.length() / 1024 > config.maxLogSize) clearLogs()
            logFile.appendText(parsedMsg)
        }
    }

    override fun writeConfig(json: String) {
        synchronized(configLock) {
            runCatching {
                val newConfig = JsonConfig.parse(json)
                cleanRemnants(newConfig)
                if (newConfig.configVersion != BuildConfig.CONFIG_VERSION) {
                    logW(TAG) { "Sync config: version mismatch, need reboot" }
                    return
                }
                config = newConfig
                configGeneration.incrementAndGet()
                uidHideCache.clear()
                val tmpFile = File(configFile.parentFile, "${configFile.name}.tmp")
                tmpFile.writeText(json)
                if (!tmpFile.renameTo(configFile)) {
                    configFile.writeText(json)
                    tmpFile.delete()
                }
                frameworkHooks.forEach(IFrameworkHook::onConfigChanged)
                uidHideCache.clear()

                // remove filter counts for apps if they are not in config
                filterHolder.filterCounts.removeIf { key, _ -> !config.scope.containsKey(key) }
            }.onSuccess {
                logD(TAG) { "Config synced" }
            }.onFailure {
                return@synchronized
            }
        }

        writeFilterCount(true)
    }

    private fun writeFilterCount(force: Boolean = false) {
        synchronized(configLock) {
            if (!force && totalFilterCount % 100 != 0) {
                return
            }

            runCatching {
                filterCountFile.writeText(filterHolder.toString())
            }.onSuccess {
                logD(TAG) { "Filter count synced" }
            }.onFailure {
                return@onFailure
            }
        }
    }

    override fun getServiceVersion() = BuildConfig.SERVICE_VERSION

    override fun getFilterCount() = totalFilterCount

    override fun getLogs() = synchronized(loggerLock) {
        logFile.readText()
    }

    override fun clearLogs() {
        synchronized(loggerLock) {
            oldLogFile.delete()
            logFile.renameTo(oldLogFile)
            logFile.createNewFile()
        }
    }

    override fun handlePackageEvent(eventType: String?, packageName: String?, extras: Bundle?) {
        if (eventType == null || packageName == null) return

        AppPresets.instance.apply {
            when (eventType) {
                Intent.ACTION_PACKAGE_ADDED -> {
                    val replacing = extras?.getBoolean(Intent.EXTRA_REPLACING) == true
                    if (replacing) {
                        handlePackageRemoved(packageName)
                    }
                    val uid = extras?.getInt(Intent.EXTRA_UID, -1) ?: -1
                    val userId = if (uid >= 0) uid / 100000 else 0
                    handlePackageAdded(pms, packageName, userId)
                    val snapshot = refreshPackageSignature(packageName)
                    writePresetCacheAsync(snapshot)
                }
                Intent.ACTION_PACKAGE_REMOVED -> {
                    // ignore package updates
                    if (extras?.getBoolean(Intent.EXTRA_REPLACING) == true) {
                        return
                    }

                    handlePackageRemoved(packageName)
                    val snapshot = refreshPackageSignature(packageName)
                    writePresetCacheAsync(snapshot)
                }
            }
        }
    }

    private fun refreshPackageSignature(packageName: String): Set<String> {
        val updated = mutableSetOf<String>()
        binderLocalScope {
            UserManagerApis.getUserIdsNoThrow().forEach { id ->
                getPackageInfoCompat(pms, packageName, 0L, id)?.applicationInfo?.let {
                    updated.add(buildAppSignature(it))
                }
            }
        }
        return synchronized(presetSyncLock) {
            cachedAppSignatures.removeAll { it.startsWith("$packageName@") }
            cachedAppSignatures.addAll(updated)
            cachedAppSignatures.toSet()
        }
    }

    override fun getPackagesForPreset(presetName: String) =
        AppPresets.instance.getPresetByName(presetName)?.packages?.toTypedArray()

    override fun readConfig() = config.toString()

    override fun forceStop(packageName: String?, userId: Int) {
        binderLocalScope {
            runCatching {
                ActivityManagerApis.forceStopPackage(packageName, userId)
            }.onFailure { error ->
                this.log(Log.ERROR, TAG, error.stackTraceToString())
            }
        }
    }

    override fun log(level: Int, tag: String, message: String) {
        logWithLevel(level, tag) { message }
    }

    override fun getPackageNames(userId: Int) = binderLocalScope {
        getInstalledApplicationsCompat(pms, 0L, userId).map { it.packageName }.toTypedArray()
    }

    override fun getPackageInfo(
        packageName: String,
        userId: Int
    ) = binderLocalScope {
        getPackageInfoCompat(pms, packageName, 0L, userId)
    }

    override fun listAllSettings(databaseName: String): Array<String> {
        val settingClass = when (databaseName) {
            Constants.SETTINGS_GLOBAL -> Settings.Global::class.java
            Constants.SETTINGS_SECURE -> Settings.Secure::class.java
            Constants.SETTINGS_SYSTEM -> Settings.System::class.java
            else -> throw IllegalArgumentException("Invalid database name $databaseName")
        }

        val readableVariables = settingClass.declaredFields.mapNotNull { field ->
            if (field.isStatic && field.type.simpleName == "String") field.get(null) as String else null
        }

        return readableVariables.sorted().toTypedArray()
    }

    override fun getLogFileLocation(): String = logFile.absolutePath

    override fun reloadPresetsFromScratch() {
        val (apps, signatures) = collectAppsAndSignatures()

        AppPresets.instance.reloadPresets(apps)
        logI(TAG) { "All presets are loaded" }
        writePresetCacheAsync(signatures)
    }

    private fun collectAppsAndSignatures(): Pair<List<ApplicationInfo>, Set<String>> {
        val apps = mutableListOf<ApplicationInfo>().apply {
            binderLocalScope {
                UserManagerApis.getUserIdsNoThrow().forEach { id ->
                    addAll(getInstalledApplicationsCompat(pms, 0L, id))
                }
            }
        }
        val signatures = apps.mapTo(mutableSetOf()) { buildAppSignature(it) }
        synchronized(presetSyncLock) {
            cachedAppSignatures.clear()
            cachedAppSignatures.addAll(signatures)
        }
        return apps to signatures
    }

    private fun buildAppSignature(appInfo: ApplicationInfo): String =
        "${appInfo.packageName}@${appInfo.sourceDir.orEmpty()}"

    private fun writePresetCacheAsync(
        signaturesSnapshot: Set<String> = synchronized(presetSyncLock) { cachedAppSignatures.toSet() }
    ) {
        if (signaturesSnapshot.isEmpty()) return
        executor.execute {
            runCatching {
                val data = AppPresets.instance.exportCache(signaturesSnapshot, BuildConfig.APP_VERSION_CODE)
                val payload = data.toString()
                val tmpFile = File(presetCacheFile.parentFile, "${presetCacheFile.name}.tmp")
                tmpFile.writeText(payload)
                if (!tmpFile.renameTo(presetCacheFile)) {
                    presetCacheFile.writeText(payload)
                    tmpFile.delete()
                }
            }.onFailure { e ->
                logW(TAG, e) { "Failed to write preset_cache.json" }
            }
        }
    }

    private fun loadOrReloadPresets() {
        val (apps, signatures) = collectAppsAndSignatures()

        val loadedFromCache = runCatching {
            if (!presetCacheFile.exists()) return@runCatching false
            val cached = PresetCache.parse(presetCacheFile.readText())
            if (cached.appVersionCode != BuildConfig.APP_VERSION_CODE) {
                logI(TAG) { "Preset cache version mismatch, rebuilding presets" }
                return@runCatching false
            }
            if (cached.allAppsList != signatures) {
                logI(TAG) { "Installed apps changed offline, rebuilding presets" }
                return@runCatching false
            }
            AppPresets.instance.loadFromCache(cached)
            logI(TAG) { "Presets loaded from cache (${signatures.size} apps)" }
            true
        }.getOrElse { e ->
            logW(TAG, e) { "Failed to read preset cache, rebuilding" }
            false
        }

        if (!loadedFromCache) {
            AppPresets.instance.reloadPresets(apps)
            logI(TAG) { "All presets are loaded (${signatures.size} apps)" }
            writePresetCacheAsync(signatures)
        }
    }

    override fun getDetailedFilterStats() = filterHolder.toString()

    override fun clearFilterStats() {
        synchronized(configLock) {
            filterHolder.filterCounts.clear()
        }

        writeFilterCount(true)
    }

    override fun getServiceVersionName() = BuildConfig.APP_VERSION_NAME

    override fun readFD(type: Int): ParcelFileDescriptor {
        return when (type) {
            PARCEL_TYPE_LOG -> {
                ParcelFileDescriptor.open(logFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            PARCEL_TYPE_CONFIG -> {
                ParcelFileDescriptor.open(configFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            else -> throw RemoteException("Invalid type for read: $type")
        }
    }

    override fun writeFD(type: Int, fd: ParcelFileDescriptor) {
        val receiveStream = FileInputStream(fd.fileDescriptor)

        when (type) {
            PARCEL_TYPE_CONFIG -> {
                writeConfig(receiveStream.readBytes().decodeToString())
            }
            else -> throw RemoteException("Invalid type for write: $type")
        }

        receiveStream.close()
        fd.close()
    }
}
