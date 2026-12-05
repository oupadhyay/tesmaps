package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCodeTest {

    @Test
    fun generatedCodeHasExpectedLengthAndUnambiguousAlphabet() {
        val forbidden = setOf('0', 'O', '1', 'I')
        repeat(50) {
            val code = PairingCodeGenerator.generate()
            assertEquals(8, code.length)
            assertTrue(code.all { it in 'A'..'Z' || it in '2'..'9' })
            assertTrue(code.none { it in forbidden })
        }
    }

    @Test
    fun normalizeAndDisplayFormattingMatchSpec() {
        assertEquals("TESMAPS1", PairingCodeGenerator.normalize("  tesm-aps 1 "))
        assertEquals("TESM APS1", PairingCodeGenerator.formatForDisplay("tesm-aps1"))
    }
}
