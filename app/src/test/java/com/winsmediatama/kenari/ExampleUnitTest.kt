package com.winsmediatama.kenari

import com.winsmediatama.kenari.data.toFirestoreDocId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun firestoreDocIdSanitizationWorks() {
        assertEquals("KTS-001", toFirestoreDocId("KTS-001"))
        val sanitized = toFirestoreDocId("KTS/001 2026")
        assertTrue(sanitized.matches(Regex("^[a-zA-Z0-9_\\-]+$")))
    }
}
