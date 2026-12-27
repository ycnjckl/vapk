package com.vapk.core.scheduler

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileSchedulerStateStoreTest {
    @Test
    fun tombstoneSurvivesProfileDeletionAndBlocksLateSnapshotRecreation() {
        val root = Files.createTempDirectory("vapk-state-store-test").toFile()
        try {
            val profileDir = File(root, "profiles/s1")
            val store = FileSchedulerStateStore({ profileDir })
            store.tombstoneSubscription("s1")
            profileDir.deleteRecursively()
            assertTrue(store.isSubscriptionTombstoned("s1"))

            val snap = SchedulerSnapshot.create("s1", "p", 10L)
            store.saveSchedulerSnapshot(snap)
            assertFalse("late save must not recreate the deleted profile dir", profileDir.exists())
            assertNull(store.loadSchedulerSnapshot("s1", "p"))

            store.clearSubscriptionTombstone("s1")
            store.saveSchedulerSnapshot(snap)
            assertNotNull(store.loadSchedulerSnapshot("s1", "p"))
        } finally {
            root.deleteRecursively()
        }
    }
}
