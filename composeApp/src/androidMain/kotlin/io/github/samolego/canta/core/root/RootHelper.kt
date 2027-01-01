package io.github.samolego.canta.core.root

import android.content.Context
import android.os.Process
import io.github.samolego.canta.core.RootAccess
import io.github.samolego.canta.core.HelperCommands
import io.github.samolego.canta.core.helperCommand
import io.github.samolego.canta.core.helperOperation
import io.github.samolego.canta.core.rootAccessOf
import io.github.samolego.canta.packages.OperationResult
import io.github.samolego.canta.util.LogUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Runs the on-device helper as root through `su`, from Canta's own APK, so
 * neither Shizuku nor Sui is needed.
 */
class RootHelper(private val context: Context) {

    private companion object {
        const val TAG = "RootHelper"

        /** Long enough to answer a root manager's prompt (Magisk before 31.1 allows up to 60 seconds). */
        const val CHECK_TIMEOUT_MS = 70_000L
    }

    /** For reading process output; see [su] for why that isn't tied to the caller. */
    private val readers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The helper's command line. The user is the one Canta runs in, like with Shizuku. */
    private fun helperCommand(arguments: String): String {
        val apk = context.applicationInfo.sourceDir.replace("'", "'\\''")
        return helperCommand("'$apk'", userId = Process.myUserHandle().hashCode(), arguments)
    }

    /**
     * Checks that the helper runs as root. Some root managers ask the user
     * then; others (KernelSU, Magisk from 31.1 on) refuse until the user
     * allows it in the manager's app.
     */
    suspend fun check(): RootAccess {
        val output = mutableListOf<String>()
        val finished = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
            try {
                su("id -u; ${helperCommand("version")}").collect { output += it }
            } catch (e: IOException) {
                LogUtils.w(TAG, "Root check failed: ${e.message}")
            }
        }
        if (finished == null) LogUtils.w(TAG, "Root check timed out")
        return rootAccessOf(output).also { LogUtils.i(TAG, "Root access: $it") }
    }

    /** Uninstalls [packageNames] for the user; one result per package, as each completes. */
    fun uninstall(packageNames: List<String>, resetToFactory: Boolean): Flow<OperationResult> =
        operate(HelperCommands.uninstall(resetToFactory), packageNames)

    /** Reinstalls [packageNames] for the user; one result per package, as each completes. */
    fun reinstall(packageNames: List<String>): Flow<OperationResult> =
        operate(HelperCommands.REINSTALL, packageNames)

    private fun operate(command: String, packageNames: List<String>) =
        helperOperation(command, packageNames) { arguments -> su(helperCommand(arguments)) }

    /**
     * Runs [script] as root and emits its stdout line by line. Fails with an
     * [IOException] if there is no `su` or it exits unsuccessfully.
     *
     * The output is read outside the collecting coroutine. Reads can't be
     * cancelled, and destroying the process doesn't always end them, as Canta
     * may not kill a process that became root. This way, cancelling (e.g.
     * closing the dialog while the root manager is asking) returns at once.
     */
    private fun su(script: String): Flow<String> = flow {
        // Found through PATH: its location differs between root managers.
        val process = ProcessBuilder("su", "-c", script).start()
        val lines = Channel<String>(Channel.UNLIMITED)
        val errors = readers.async { runCatching { process.errorStream.bufferedReader().readText() }.getOrDefault("") }
        readers.launch {
            try {
                process.inputStream.bufferedReader().forEachLine { lines.trySend(it) }
                val exitCode = process.waitFor()
                val stderr = errors.await().trim()
                if (stderr.isNotEmpty()) LogUtils.w(TAG, "su: ${stderr.take(500)}")
                lines.close(if (exitCode == 0) null else IOException("su exited with $exitCode"))
            } catch (e: IOException) {
                lines.close(e)
            }
        }
        try {
            for (line in lines) emit(line)
        } finally {
            process.destroy()
        }
    }.flowOn(Dispatchers.IO)
}
