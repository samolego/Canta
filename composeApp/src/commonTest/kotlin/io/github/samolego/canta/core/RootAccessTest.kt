package io.github.samolego.canta.core

import io.github.samolego.canta.packages.PROTOCOL_VERSION
import kotlin.test.Test
import kotlin.test.assertEquals

class RootAccessTest {

    @Test
    fun rootWithTheCurrentHelperIsGranted() {
        assertEquals(RootAccess.Granted, rootAccessOf(listOf("WARNING: linker: unrelated", "0", "$PROTOCOL_VERSION")))
    }

    @Test
    fun missingOrRefusingSuIsDenied() {
        assertEquals(RootAccess.Denied, rootAccessOf(emptyList()))
        assertEquals(RootAccess.Denied, rootAccessOf(listOf("Permission denied")))
    }

    @Test
    fun suWithAnotherUidIsDenied() {
        assertEquals(RootAccess.Denied, rootAccessOf(listOf("2000", "$PROTOCOL_VERSION")))
    }

    @Test
    fun rootWithoutAWorkingHelperIsToldApart() {
        assertEquals(RootAccess.HelperFailed, rootAccessOf(listOf("0")))
        assertEquals(RootAccess.HelperFailed, rootAccessOf(listOf("0", "${PROTOCOL_VERSION + 1}")))
    }
}
