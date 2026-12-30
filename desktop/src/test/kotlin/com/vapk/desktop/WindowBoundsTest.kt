package com.vapk.desktop

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class WindowBoundsTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("vapk-window-bounds-test").toFile()
        DesktopStore.init(dir)
    }

    @After
    fun tearDown() {
        runCatching { dir.deleteRecursively() }
    }

    @Test
    fun missingWindowBoundsReturnsNull() {
        assertNull(DesktopStore.loadWindowBounds())
    }

    @Test
    fun windowBoundsRoundTripAndPreserveOtherState() {
        DesktopStore.setActiveSubscriptionId("sub-window-test")
        DesktopStore.saveWindowBounds(120, 80, 1180, 760, maximized = true)

        val bounds = DesktopStore.loadWindowBounds()
        assertEquals(WindowBounds(120, 80, 1180, 760, true), bounds)
        assertEquals("sub-window-test", DesktopStore.getActiveSubscriptionId())
    }

    @Test
    fun missingCoordinatesRemainNull() {
        DesktopStore.saveWindowBounds(null, null, 1000, 700, maximized = false)
        val bounds = DesktopStore.loadWindowBounds()
        assertEquals(WindowBounds(null, null, 1000, 700, false), bounds)
    }

    @Test
    fun saveClampsInvalidSmallDimensions() {
        DesktopStore.saveWindowBounds(10, 20, 100, 50, maximized = false)
        val bounds = DesktopStore.loadWindowBounds()
        assertEquals(640, bounds?.width)
        assertEquals(480, bounds?.height)
    }

    @Test
    fun loadRejectsCorruptOrTinyStoredDimensions() {
        File(dir, "state.properties").writeText(
            "windowX=10\nwindowY=20\nwindowWidth=120\nwindowHeight=80\nwindowMaximized=true\n",
        )
        assertNull(DesktopStore.loadWindowBounds())

        File(dir, "state.properties").writeText(
            "windowWidth=not-a-number\nwindowHeight=800\n",
        )
        assertNull(DesktopStore.loadWindowBounds())
    }
}
