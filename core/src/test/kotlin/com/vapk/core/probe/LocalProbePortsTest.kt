package com.vapk.core.probe

import java.io.IOException
import java.net.ServerSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalProbePortsTest {
    @Test
    fun allocatesPortsAwayFromEphemeralAndReservedRanges() {
        val count = 16
        val base = LocalProbePorts.allocate(count)
        assertTrue(base in 20_000..(32_000 - count))
        val range = base until base + count
        assertTrue(range.none { it in 32_768..60_999 })
        assertTrue(range.none { it in 49_152..65_535 })
    }

    @Test
    fun skipsReservedRangesThatOverlapCandidateRange() {
        val base = LocalProbePorts.allocate(
            count = 2,
            minPort = 20_000,
            maxPort = 20_006,
            reservedRanges = listOf(20_000..20_003),
        )
        assertEquals(20_004, base)
    }

    @Test
    fun skipsExcludedBasesAndOccupiedPorts() {
        val threw = try {
            LocalProbePorts.allocate(
                count = 1,
                minPort = 20_000,
                maxPort = 20_004,
                excludeBases = setOf(20_000, 20_001, 20_002, 20_003),
            )
            false
        } catch (_: IOException) {
            true
        }
        assertTrue(threw)

        ServerSocket(0).use { socket ->
            val occupied = socket.localPort
            // The neighbour port may also be transiently occupied by another process; allow a
            // wider scan window so this test checks the skip behaviour without being flaky.
            val base = LocalProbePorts.allocate(1, minPort = occupied, maxPort = occupied + 50)
            assertNotEquals(occupied, base)
        }
    }
}
