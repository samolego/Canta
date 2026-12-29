package io.github.samolego.canta.util

import io.github.samolego.canta.data.AppBlobStorage
import io.github.samolego.canta.data.proto.ProtoBlobStore
import io.github.samolego.canta.data.proto.ScoreCacheProto
import io.github.samolego.canta.data.proto.ScoreFileProto
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException

/**
 * The community scores, read from the static files the server publishes once a day
 * ([TelemetryConfig.SCORES_URL]) and cached in [storage]:
 *
 * - `all.json`: the overall rows,
 * - `rom/<rom>/<version>.json`: a ROM version's rows, version -1 for the whole ROM family.
 *
 * A cached file is used as is for [TelemetryConfig.SCORES_MAX_AGE], then checked again with a
 * conditional request (when [conditional]), so an unchanged file is never downloaded twice. A
 * file that can't be checked (offline) is used as cached, however old. A ROM file the server
 * doesn't have means no scores for that ROM yet; it is remembered like any other file.
 */
class PublishedScores(
    private val client: HttpClient,
    storage: AppBlobStorage,
    /** Whether to send `If-None-Match`; off on the web, see [io.github.samolego.canta.core.cantaAppDependencies]. */
    private val conditional: Boolean,
    private val baseUrl: String = TelemetryConfig.SCORES_URL,
    private val now: () -> Long = ::currentTimeMillis,
) {
    private companion object {
        const val TAG = "PublishedScores"
        const val OVERALL = "all.json"

        /** ROM names the server publishes files for; anything else has no file. */
        val ROM_NAME = Regex("[a-z0-9_]+")

        fun romPath(rom: String, version: Int) = "rom/$rom/$version.json"
    }

    private val store = ProtoBlobStore(storage, ScoreCacheProto.serializer(), ScoreCacheProto(), TAG)

    /**
     * Community scores by package name, or null if the overall ones are neither cached nor
     * downloadable. With a known ROM in [device] its family's and version's rows are added; if
     * either can't be had, those rows are left out.
     */
    suspend fun fetch(device: DeviceContext?): Map<String, CommunityScore>? {
        val check = Check()
        val rom = device?.takeIf { it.hasRom }?.rom?.lowercase()?.takeIf { ROM_NAME.matches(it) }
        // Nothing is confirmed when the overall file can't be had, so there is nothing to save then.
        val overall = load(OVERALL, check) ?: return null
        val family = if (rom != null) load(romPath(rom, -1), check).orEmpty() else emptyMap()
        val forDevice = if (rom != null) load(romPath(rom, device!!.romVersion), check).orEmpty() else emptyMap()
        if (check.confirmed.isNotEmpty()) save(check.confirmed)
        return combineScores(overall, family, forDevice, device)
    }

    /** What one [fetch] learned from the server. */
    private class Check {
        /** Files the server confirmed, to be saved. */
        val confirmed = mutableListOf<ScoreFileProto>()

        /** Whether a download failed; a missing file then may mean the site is down, not that it has no scores. */
        var failed = false
    }

    /** The rows of the file at [path]: cached while fresh, else checked with the server. */
    private suspend fun load(path: String, check: Check): Map<String, PackageScore>? {
        // A cached file that doesn't parse is as good as none.
        var cached = store.state.value.files.firstOrNull { it.path == path }
        val cachedRows = cached?.let { parseOrNull(it.body) }
        if (cachedRows == null) cached = null
        val age = now() - (cached?.checkedAt ?: 0)
        if (cached != null && age >= 0 && age < TelemetryConfig.SCORES_MAX_AGE.inWholeMilliseconds) return cachedRows

        // Only a server that answers otherwise is believed when it says a ROM file doesn't exist.
        val missingIsEmpty = path != OVERALL && !check.failed
        val file = download(path, cached, missingIsEmpty)
        if (file == null) {
            // Offline or refused: an old file is better than none.
            check.failed = true
            return cachedRows
        }
        if (cached != null && file.body == cached.body) {
            check.confirmed += file
            return cachedRows
        }
        val rows = parseOrNull(file.body)
        if (rows == null) {
            LogUtils.w(TAG, "Downloaded $path is invalid")
            return cachedRows
        }
        check.confirmed += file
        return rows
    }

    /**
     * The file at [path] as the server has it now; null if that can't be known. A missing file
     * counts as one without rows (no scores for that ROM yet) if [missingIsEmpty].
     */
    private suspend fun download(path: String, cached: ScoreFileProto?, missingIsEmpty: Boolean): ScoreFileProto? = try {
        val etag = cached?.etag?.takeIf { conditional && it.isNotEmpty() }
        val response = client.get(baseUrl + path) {
            if (etag != null) header(HttpHeaders.IfNoneMatch, etag)
        }
        when {
            response.status == HttpStatusCode.NotModified && cached != null -> cached.copy(checkedAt = now())
            response.status.isSuccess() ->
                ScoreFileProto(path, response.headers[HttpHeaders.ETag].orEmpty(), response.bodyAsText(), now())
            response.status == HttpStatusCode.NotFound && missingIsEmpty -> ScoreFileProto(path, "", "[]", now())
            else -> {
                LogUtils.w(TAG, "Fetching $path failed: ${response.status}")
                null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        LogUtils.w(TAG, "Fetching $path failed: $e")
        null
    }

    /** Stores the [confirmed] files, dropping ones not needed for [TelemetryConfig.SCORES_KEEP]. */
    private suspend fun save(confirmed: List<ScoreFileProto>) {
        val paths = confirmed.mapTo(HashSet()) { it.path }
        val keepAfter = now() - TelemetryConfig.SCORES_KEEP.inWholeMilliseconds
        store.update { cache ->
            cache.copy(files = cache.files.filter { it.path !in paths && it.checkedAt > keepAfter } + confirmed)
        }
    }

    private fun parseOrNull(json: String): Map<String, PackageScore>? =
        runCatching { parseScores(json) }.getOrNull()
}
