package io.github.samolego.canta.ui.viewmodel

import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.samolego.canta.CANTA_PACKAGE_NAME
import io.github.samolego.canta.BuildFlags
import io.github.samolego.canta.core.CantaHandler
import io.github.samolego.canta.data.app.AppInfo
import io.github.samolego.canta.data.app.Filter
import io.github.samolego.canta.data.bloat.BloatData
import io.github.samolego.canta.data.bloat.BloatRepository
import io.github.samolego.canta.generated.resources.Res
import io.github.samolego.canta.generated.resources.canta_description
import io.github.samolego.canta.ui.AppsType
import io.github.samolego.canta.util.LogUtils
import io.github.samolego.canta.util.CommunityScore
import io.github.samolego.canta.util.DeviceContext
import io.github.samolego.canta.util.fakeScores
import io.github.samolego.canta.util.PackageTelemetry
import io.github.samolego.canta.util.currentTimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

data class AppOperationSummary(val succeeded: Int, val unconfirmedPackages: List<String>)

/** The app list: loading apps and their bloat info, filtering, selection and (un)installing. */
class AppListViewModel(
    private val cantaHandler: CantaHandler,
    private val bloatRepository: BloatRepository,
    /** Opt-in analytics; null when there is none (tests). */
    private val telemetry: PackageTelemetry? = null,
) : ViewModel() {

    companion object {
        private const val TAG = "AppListViewModel"
        /** Apply streamed icons after this many arrive... */
        private const val ICON_APPLY_BATCH = 20
        /** ...or after this long, whichever comes first. */
        private const val ICON_APPLY_INTERVAL_MS = 100L
        private const val UAD_CREDIT =
            "Universal Debloater Alliance (https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation)"
    }

    private val _apps = mutableStateListOf<AppInfo>()

    private val _scores = MutableStateFlow<Map<String, CommunityScore>>(emptyMap())

    /** Community scores by package name; empty while analytics is off. Shown next to, never instead of, the bloat info. */
    val scores: StateFlow<Map<String, CommunityScore>> = _scores

    /** What the server said last (or nothing, with analytics off); shown whenever fake scores are off. */
    private var realScores: Map<String, CommunityScore> = emptyMap()

    private val _fakeScores = MutableStateFlow(false)

    /** Debug only, never persisted: show made-up scores instead of fetching any. */
    val fakeScoresEnabled: StateFlow<Boolean> = _fakeScores

    fun setFakeScores(enabled: Boolean) {
        // Fake scores only exist in debug builds.
        _fakeScores.value = enabled && BuildFlags.IS_DEBUG
        viewModelScope.launch { applyScores() }
    }

    private val _previewScores = MutableStateFlow(false)

    /** Debug only, never persisted: fetch provisional scores (needs a preview key) instead of the published ones. */
    val previewScoresEnabled: StateFlow<Boolean> = _previewScores

    fun setPreviewScores(enabled: Boolean) {
        _previewScores.value = enabled && BuildFlags.IS_DEBUG && BuildFlags.PREVIEW_KEY.isNotEmpty()
        if (analyticsOn) reloadScores()
    }

    private var analyticsOn = false

    /** The device the [realScores] were fetched for; they are fetched again once a different one is known. */
    private var scoresFor: DeviceContext? = null

    /** Whether the last fetch failed (e.g. offline); the next (re)load then tries again. */
    private var scoresFailed = false

    private var scoresJob: Job? = null

    /** Cancels a fetch that is still running, so a late answer (for another device) can't replace a newer one. */
    private fun reloadScores() {
        val telemetry = telemetry ?: return
        scoresJob?.cancel()
        scoresFailed = false
        scoresJob = viewModelScope.launch {
            scoresFor = telemetry.deviceContext()
            val fetched = telemetry.fetchScores(preview = _previewScores.value)
            scoresFailed = fetched == null
            realScores = fetched.orEmpty()
            applyScores()
        }
    }

    /**
     * Fetches the scores again if the last fetch failed, or if another device is connected now: one may
     * only become known after the start (ADB targets connect later), and then per-ROM scores are due.
     */
    private fun refreshScores() {
        val telemetry = telemetry ?: return
        viewModelScope.launch {
            val device = telemetry.deviceContext()
            if (analyticsOn && (scoresFailed || (device != null && device != scoresFor))) reloadScores()
        }
    }

    private suspend fun applyScores() {
        _scores.value = if (_fakeScores.value) fakeScores(_apps.toList(), telemetry?.deviceContext()) else realScores
    }

    /** The device (and user) the pending-reboot check last ran for since the app started. */
    private var survivorsCheckedFor: String? = null

    init {
        telemetry?.let { telemetry ->
            // Fetched when analytics is on at start (or gets turned on), cleared when it is turned off.
            viewModelScope.launch {
                telemetry.analyticsEnabled.collect { enabled ->
                    analyticsOn = enabled
                    if (enabled) reloadScores() else {
                        scoresJob?.cancel()
                        realScores = emptyMap()
                        scoresFor = null
                        applyScores()
                    }
                }
            }
        }
    }

    /** All apps, regardless of search and filters. */
    val apps: List<AppInfo> get() = _apps

    val selectedApps = mutableStateSetOf<String>()

    var searchQuery by mutableStateOf("")
    var onlySystem by mutableStateOf(true)
    var isLoading by mutableStateOf(false)
        private set
    var isLoadingBadges by mutableStateOf(false)
        private set

    var selectedFilter by mutableStateOf(Filter.any)

    val selectedAppsSorted by derivedStateOf {
        sortedList.filter { it.packageName in selectedApps }
    }

    private val sortedList by derivedStateOf {
        _apps.filter { selectedFilter.shouldShow(it) }
            .sortedWith(compareBy { it.name.lowercase() })
    }

    /** The apps matching the search query and filters. */
    val appList by derivedStateOf {
        sortedList
            .filter {
                it.name.contains(searchQuery, true) ||
                    it.packageName.contains(searchQuery, true)
            }
            .filter { it.isSystemApp || !onlySystem }
    }

    private var loadJob: Job? = null

    /** Icons received so far; kept across reloads, since icons rarely change. */
    private val iconCache = mutableMapOf<String, ImageBitmap>()

    /**
     * Packages a finished icon load gave no icon for (none, unreadable, or no
     * memory to decode it). Not asked for again, or every reload would render
     * all icons just to retry these.
     */
    private val noIcon = mutableSetOf<String>()

    private fun needsIcon(app: AppInfo) = app.icon == null && app.packageName !in iconCache && app.packageName !in noIcon

    /**
     * (Re)loads all apps, cancelling a load that is still running. The
     * returned job completes once apps, badges and streamed icons are loaded.
     */
    fun loadApps(): Job {
        loadJob?.cancel()
        return viewModelScope.launch { load() }.also { loadJob = it }
    }

    private suspend fun load() = coroutineScope {
        isLoading = true
        isLoadingBadges = true
        try {
            val start = currentTimeMillis()
            val all = cantaHandler.loadApps().distinctBy { it.packageName }
            LogUtils.i(TAG, "Loaded ${all.size} apps (uninstalled=${all.count { it.isUninstalled }}) in ${currentTimeMillis() - start}ms")

            // Show the list right away; a reload keeps the previous badges until the new ones arrive.
            val previous = _apps.associateBy { it.packageName }
            _apps.clear()
            _apps.addAll(
                all.map { app ->
                    app.copy(
                        bloatData = app.bloatData ?: previous[app.packageName]?.bloatData,
                        icon = app.icon ?: iconCache[app.packageName],
                    )
                }
            )
            isLoading = false
            if (_fakeScores.value) applyScores()
            refreshScores()
            checkSurvivors(all)

            // Icons and badges load in parallel.
            val missing = all.filter(::needsIcon).mapTo(mutableSetOf()) { it.packageName }
            if (missing.isNotEmpty()) {
                val skip = all.mapTo(mutableSetOf()) { it.packageName } - missing
                launch { streamIcons(missing, skip) }
            }
            val badgesStart = currentTimeMillis()
            applyBloatData(bloatRepository.load())
            LogUtils.i(TAG, "Loaded badges in ${currentTimeMillis() - badgesStart}ms")
        } finally {
            isLoading = false
            isLoadingBadges = false
        }
    }

    /** After the first successful load, and again when another device or user is loaded, reports uninstalls that survived a reboot. */
    private fun checkSurvivors(loaded: List<AppInfo>) {
        if (telemetry == null || loaded.isEmpty()) return
        viewModelScope.launch {
            val device = telemetry.deviceKey() ?: return@launch
            if (device == survivorsCheckedFor) return@launch
            survivorsCheckedFor = device
            telemetry.resolveSurvivors(loaded)
        }
    }

    private suspend fun applyBloatData(bloat: Map<String, BloatData>) {
        val cantaBloat = BloatData(description = getString(Res.string.canta_description, UAD_CREDIT), removalLevel = null)
        for (index in _apps.indices) {
            val app = _apps[index]
            val bloatData = if (app.packageName == CANTA_PACKAGE_NAME) cantaBloat else bloat[app.packageName]
            if (bloatData != null && bloatData != app.bloatData) _apps[index] = app.copy(bloatData = bloatData)
        }
    }

    /**
     * Applies icons the handler streams (ADB targets load them lazily through
     * the on-device helper) in small chunks, so the list fills in top-down
     * without recomposing for every single icon. Only [missing] icons are
     * rendered; [skip] (the rest) are passed to the handler to leave out.
     */
    private suspend fun streamIcons(missing: Set<String>, skip: Set<String>) {
        val start = currentTimeMillis()
        val chunk = mutableMapOf<String, ImageBitmap>()
        var lastApplied = start
        val finished = try {
            cantaHandler.loadIcons(skip).collect { (packageName, icon) ->
                iconCache[packageName] = icon
                chunk[packageName] = icon
                if (chunk.size >= ICON_APPLY_BATCH || currentTimeMillis() - lastApplied >= ICON_APPLY_INTERVAL_MS) {
                    applyIcons(chunk)
                    chunk.clear()
                    lastApplied = currentTimeMillis()
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LogUtils.w(TAG, "Loading icons stopped early: $e")
            false
        }
        applyIcons(chunk)
        // Only once the load finished: a cancelled or failed one may not have reached them yet.
        if (finished) noIcon += missing - iconCache.keys
        LogUtils.i(TAG, "Loaded ${iconCache.size} icons (${noIcon.size} without) in ${currentTimeMillis() - start}ms")
    }

    private fun applyIcons(icons: Map<String, ImageBitmap>) {
        if (icons.isEmpty()) return
        for (index in _apps.indices) {
            val app = _apps[index]
            if (app.icon == null) icons[app.packageName]?.let { _apps[index] = app.withIcon(it) }
        }
    }

    /**
     * Uninstalls ([AppsType.INSTALLED]) or reinstalls ([AppsType.UNINSTALLED])
     * every selected app, updating the list as each one succeeds.
     */
    suspend fun applyToSelected(type: AppsType, resetToFactory: Boolean = false): AppOperationSummary {
        val packageNames = selectedApps.toList()
        val unconfirmedPackages = packageNames.toMutableSet()
        val results = when (type) {
            AppsType.INSTALLED -> cantaHandler.uninstallApps(packageNames, resetToFactory)
            AppsType.UNINSTALLED -> cantaHandler.reinstallApps(packageNames)
        }
        val before = _apps.associateBy { it.packageName }
        val confirmedApps = mutableListOf<AppInfo>()
        results.collect { result ->
            if (!result.success) {
                LogUtils.w(TAG, "${type.name.lowercase()} '${result.packageName}' failed: ${result.message} (${result.status})")
            } else if (unconfirmedPackages.remove(result.packageName)) {
                before[result.packageName]?.let(confirmedApps::add)
                setUninstalled(result.packageName, uninstalled = type == AppsType.INSTALLED)
                selectedApps.remove(result.packageName)
            }
        }
        if (telemetry != null && confirmedApps.isNotEmpty()) {
            when (type) {
                AppsType.INSTALLED -> telemetry.recordUninstalls(confirmedApps, batchSize = packageNames.size)
                AppsType.UNINSTALLED -> telemetry.recordReinstalls(confirmedApps)
            }
        }
        return AppOperationSummary(
            succeeded = packageNames.size - unconfirmedPackages.size,
            unconfirmedPackages = unconfirmedPackages.toList(),
        )
    }

    private fun setUninstalled(packageName: String, uninstalled: Boolean) {
        val index = _apps.indexOfFirst { it.packageName == packageName }
        if (index >= 0) {
            _apps[index] = _apps[index].withUninstalled(uninstalled)
        }
    }
}
