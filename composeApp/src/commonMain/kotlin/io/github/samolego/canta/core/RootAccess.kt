package io.github.samolego.canta.core

import io.github.samolego.canta.packages.PROTOCOL_VERSION

/** Outcome of trying to use root access. */
enum class RootAccess {
    /** Canta's helper runs as root. */
    Granted,

    /**
     * There is no `su`, or it refused. These can't always be told apart: KernelSU
     * hides `su` from apps that weren't granted root.
     */
    Denied,

    /** `su` works, but Canta's helper doesn't run through it. */
    HelperFailed,
}

/**
 * Reads the [output] of `id -u` followed by the helper's `version` command,
 * run through `su`. Other lines (e.g. linker warnings) are skipped. The uid
 * is checked because KernelSU can give an app `su` with a uid other than 0.
 */
internal fun rootAccessOf(output: List<String>): RootAccess {
    val numbers = output.mapNotNull { it.trim().toIntOrNull() }
    return when {
        numbers.firstOrNull() != 0 -> RootAccess.Denied
        numbers.getOrNull(1) != PROTOCOL_VERSION -> RootAccess.HelperFailed
        else -> RootAccess.Granted
    }
}
