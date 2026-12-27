package com.vapk.desktop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowsNetworkStatusTest {
    @Test
    fun parsesNetworkCostTypes() {
        assertFalse(WindowsNetworkStatus.parseCostType("Unrestricted").metered)
        assertTrue(WindowsNetworkStatus.parseCostType("Fixed").metered)
        assertTrue(WindowsNetworkStatus.parseCostType("  Variable \n").metered)
        assertFalse(WindowsNetworkStatus.parseCostType("Fixed").roaming)
        assertFalse(WindowsNetworkStatus.parseCostType("Variable").roaming)
        assertFalse(WindowsNetworkStatus.parseCostType("unknown").metered)
        assertFalse(WindowsNetworkStatus.parseCostType("").roaming)
    }
}
