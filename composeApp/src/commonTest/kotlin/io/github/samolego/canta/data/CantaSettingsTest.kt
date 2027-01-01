package io.github.samolego.canta.data

import io.github.samolego.canta.testing.MemoryStorage
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CantaSettingsTest {

    @Test
    fun rootChoiceIsSaved() = runTest {
        val storage = MemoryStorage()
        CantaSettings(storage).setUseRoot(true)

        assertTrue(CantaSettings(storage).useRootFlow.first())
    }

    @Test
    fun rootChoiceAppliesEvenIfItCannotBeSaved() = runTest {
        val storage = MemoryStorage()
        val settings = CantaSettings(storage)

        storage.failWrites = true
        settings.setUseRoot(true)
        assertTrue(settings.useRootFlow.first())

        storage.failWrites = false
        settings.setUseRoot(true)
        storage.failWrites = true
        settings.setUseRoot(false)
        assertFalse(settings.useRootFlow.first())
        assertTrue(CantaSettings(storage).useRootFlow.first()) // A restart goes back to the saved choice.
    }
}
