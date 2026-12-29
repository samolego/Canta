package io.github.samolego.canta.util

import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Constants for the opt-in package-safety telemetry (see [Telemetry]). */
object TelemetryConfig {
    const val BASE_URL = "https://aahwoixjjlopftjqnner.supabase.co/rest/v1/rpc/"

    /** Supabase publishable key; meant to be public. */
    const val PUBLISHABLE_KEY = "sb_publishable_2gyUfMGAKMro9MtNgVXxjg_uv8vxGy-"

    /**
     * Where the community scores are published once a day as static files (GitHub Pages, see
     * `.github/workflows/publish_scores.yml`), so reading them costs the Supabase project nothing.
     */
    const val SCORES_URL = "https://samolego.github.io/Canta/scores/v1/"

    /**
     * How long downloaded score files are used before being checked again. They change once a
     * day, and a check is a conditional request that only downloads a file that changed.
     */
    val SCORES_MAX_AGE = 12.hours

    /** Cached score files not needed for this long (e.g. another device's ROM) are forgotten. */
    val SCORES_KEEP = 30.days

    /** Rows per score page (preview scores, read from Supabase); the server returns at most this many rows per request. */
    const val SCORES_PAGE_SIZE = 1000

    /** Most score pages fetched per function, as a safety cap. */
    const val SCORES_MAX_PAGES = 50

    /** Proof-of-work difficulty: about this many hashes per event. */
    const val POW_K = 10_000L

    /** Most events the server accepts per request. */
    const val MAX_EVENTS = 250

    /** Quiet time after the last queued event before the batch is sent. */
    val DEBOUNCE = 30.seconds

    /** Pending events older than this are dropped rather than sent. */
    val PENDING_MAX_AGE = 30.days
}
