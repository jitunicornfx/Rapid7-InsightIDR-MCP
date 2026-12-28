package com.jitunicornfx.insightidr.mcp

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals

class FileSupportTest {

    @Test
    fun `bestEffort runs its block and lets nothing it throws out`() {
        var ran = 0
        bestEffort { ran++ }
        // What every replaced `runCatching { ... }` relied on: a failed clean-up is not the caller's failure.
        bestEffort { ran++; throw IOException("held open by another process") }
        bestEffort<Nothing> { ran++; error("not an IOException either") }

        assertEquals(3, ran, "each block ran exactly once")
    }
}
