package io.github.samolego.canta.core

import io.github.samolego.canta.packages.HelperFraming
import io.github.samolego.canta.packages.OperationResult
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class HelperOperationsTest {

    private fun line(packageName: String) =
        HelperFraming.encodeLine(OperationResult.serializer(), OperationResult(packageName, success = true))

    @Test
    fun everyPackageGetsOneResultAndInvalidNamesNeverRun() = runTest {
        val runs = mutableListOf<String>()

        val results = helperOperation("uninstall", listOf("com.a", "com.b; reboot", "com.silent")) { arguments ->
            runs += arguments
            flow {
                emit("some warning")
                emit(line("com.a"))
                emit(line("com.a"))
                emit(line("com.never.asked"))
            }
        }.toList()

        assertEquals(listOf("uninstall com.a com.silent"), runs)
        assertEquals(
            mapOf("com.b; reboot" to false, "com.a" to true, "com.silent" to false),
            results.associate { it.packageName to it.success },
        )
        assertEquals(3, results.size)
    }

    @Test
    fun aRunThatBreaksOffFailsOnlyWhatItDidNotReport() = runTest {
        var failures = 0

        val results = helperOperation("reinstall", listOf("com.a", "com.b"), onFailure = { failures++ }) {
            flow {
                emit(line("com.a"))
                error("su exited with 1")
            }
        }.toList()

        assertEquals(listOf("com.a" to true, "com.b" to false), results.map { it.packageName to it.success })
        assertEquals(1, failures)
    }

    @Test
    fun nothingRunsIfPreparingFails() = runTest {
        val results = helperOperation("uninstall", listOf("com.a"), prepare = { false }) { error("must not run") }.toList()
        assertEquals(listOf(false), results.map { it.success })
    }
}
