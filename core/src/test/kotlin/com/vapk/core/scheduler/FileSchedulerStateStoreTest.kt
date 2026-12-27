package com.vapk.core.scheduler

import org.junit.Assert.assertEquals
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

            // Tombstone key must not depend on the optional diagnostics HMAC salt.
            DiagnosticsPrivacy.configureInstallSalt("salt-a")
            assertTrue(store.isSubscriptionTombstoned("s1"))
            DiagnosticsPrivacy.configureInstallSalt(null)
            assertTrue(store.isSubscriptionTombstoned("s1"))
            assertEquals(0L, store.subscriptionEpoch("s1"))
            assertEquals(1L, store.bumpSubscriptionEpoch("s1"))
            assertEquals(2L, store.bumpSubscriptionEpoch("s1"))
            assertEquals(3L, store.bumpSubscriptionEpoch("s1"))
            // A fresh store instance reads the persisted epoch.
            assertEquals(3L, FileSchedulerStateStore({ profileDir }).subscriptionEpoch("s1"))

            store.clearSubscriptionTombstone("s1")
            store.saveSchedulerSnapshot(snap)
            assertNotNull(store.loadSchedulerSnapshot("s1", "p"))
        } finally {
            root.deleteRecursively()
        }
    }
}
