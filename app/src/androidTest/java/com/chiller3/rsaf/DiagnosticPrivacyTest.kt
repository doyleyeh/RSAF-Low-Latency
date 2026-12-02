// SPDX-License-Identifier: GPL-3.0-only
package com.chiller3.rsaf

import org.junit.Assert.assertEquals
import org.junit.Test

class DiagnosticPrivacyTest {
    @Test fun messageBodiesAndUnknownTagsStayPrivate() {
        val entries = sequenceOf("E/GoLog   ( 123): token=synthetic-secret@example.invalid",
            "W/RcloneProvider(123): Personal/Private.jpg", "E/PrivateAccount(123): private")
        assertEquals(mapOf("GoLog.E" to 1, "RcloneProvider.W" to 1), Logcat.counts(entries))
    }
}
