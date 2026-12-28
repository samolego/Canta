package io.github.samolego.canta.util

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class FileCrashReporterTest {
    private val file = File.createTempFile("crash_report", ".txt")
    private val store = FileCrashReportStore(file)
    private val originalHandler = Thread.getDefaultUncaughtExceptionHandler()
    private val originalErr = System.err

    @AfterTest
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(originalHandler)
        System.setErr(originalErr)
        file.delete()
    }

    private fun crash() = thread(name = "crashing") { error("boom") }.join()

    @Test
    fun withoutAPreviousHandlerTheStackTraceIsStillPrinted() {
        val err = ByteArrayOutputStream()
        System.setErr(PrintStream(err, true))
        Thread.setDefaultUncaughtExceptionHandler(null)
        store.installHandler("1.0", "desktop", "test")

        crash()

        assertContains(store.read().orEmpty(), "boom")
        assertContains(err.toString(), "Exception in thread \"crashing\" java.lang.IllegalStateException: boom")
    }

    @Test
    fun aPreviousHandlerStillGetsTheException() {
        val seen = mutableListOf<String?>()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> seen += e.message }
        store.installHandler("1.0", "desktop", "test")

        crash()

        assertEquals(listOf<String?>("boom"), seen)
    }
}
