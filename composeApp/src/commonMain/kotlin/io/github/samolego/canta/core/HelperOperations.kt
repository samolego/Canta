package io.github.samolego.canta.core

import io.github.samolego.canta.packages.HELPER_MAIN_CLASS
import io.github.samolego.canta.packages.HelperFraming
import io.github.samolego.canta.packages.OperationResult
import io.github.samolego.canta.packages.isValidPackageName
import io.github.samolego.canta.util.LogUtils
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val TAG = "HelperOperations"

/** Package names per helper run; keeps commands well under adbd's length limits. */
private const val OPERATION_CHUNK_SIZE = 50

/** The shell command that starts the helper in [apk] (quoted if needed) for the Android user [userId]. */
internal fun helperCommand(apk: String, userId: Int, arguments: String): String =
    "CLASSPATH=$apk app_process /system/bin $HELPER_MAIN_CLASS --user $userId $arguments"

/** The helper's package commands, for [helperOperation]. */
internal object HelperCommands {
    const val REINSTALL = "reinstall"

    fun uninstall(resetToFactory: Boolean): String = if (resetToFactory) "uninstall --reset" else "uninstall"
}

/**
 * Runs a package [command] ([HelperCommands]) of the on-device helper for
 * [packageNames] and streams the results, however the helper is started:
 * over ADB, or through `su`.
 *
 * Every package gets exactly one result: invalid names, which never reach a
 * shell, and packages the helper didn't report on count as failed.
 *
 * @param prepare called once before the first run; if it returns false, nothing runs.
 * @param onFailure called when a run breaks off.
 * @param run starts the helper with the given arguments and emits its stdout lines.
 */
internal fun helperOperation(
    command: String,
    packageNames: List<String>,
    prepare: suspend () -> Boolean = { true },
    onFailure: suspend () -> Unit = {},
    run: (arguments: String) -> Flow<String>,
): Flow<OperationResult> = flow {
    val (valid, invalid) = packageNames.partition(::isValidPackageName)
    invalid.forEach { emit(failed(it, "Invalid package name")) }
    if (valid.isEmpty()) return@flow
    if (!prepare()) {
        valid.forEach { emit(failed(it, "Helper unavailable")) }
        return@flow
    }
    for (chunk in valid.chunked(OPERATION_CHUNK_SIZE)) {
        val pending = chunk.toMutableSet()
        try {
            run("$command ${chunk.joinToString(" ")}").collect { line ->
                val result = runCatching { HelperFraming.decodeLine(OperationResult.serializer(), line) }.getOrNull()
                if (result != null && pending.remove(result.packageName)) emit(result)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive() // Cancelled, rather than failed.
            LogUtils.e(TAG, "Helper '$command' failed", e)
            onFailure()
        }
        pending.forEach { emit(failed(it, "No result from helper")) }
    }
}

private fun failed(packageName: String, message: String) =
    OperationResult(packageName, success = false, status = OperationResult.STATUS_NO_RESULT, message = message)
