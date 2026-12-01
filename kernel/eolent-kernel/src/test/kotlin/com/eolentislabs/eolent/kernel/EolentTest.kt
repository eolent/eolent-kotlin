package com.eolentislabs.eolent.kernel

import kotlin.test.Test
import kotlin.test.assertEquals

class EolentTest {
    @Test
    fun `follows specification 0_1`() {
        assertEquals("0.1", Eolent.SPEC_VERSION)
    }
}
