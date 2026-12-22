package com.lognara.client.ui.screens.data

import com.lognara.client.data.ApiException
import com.lognara.client.data.DataSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataLoadStateTest {
    private val network = DataSnapshot(capturedAt = 200, fromCache = false, from = "a", to = "b")
    private val visible: DataLoadState<String> = DataLoadState.Content("visible", listOf(network))

    @Test
    fun refreshOfTheSameRequestKeepsVisibleDataAndNewRequestRemovesIt() {
        assertEquals(DataLoadState.Content("visible", listOf(network), refreshing = true), visible.startLoading(true))
        assertEquals(DataLoadState.Loading, visible.startLoading(false))
        assertEquals(DataLoadState.Error(offline = true), visible.startLoading(false).failed(ApiException.Offline()))
    }

    @Test
    fun failedRefreshExplainsAgeAndReason() {
        val offline = visible.startLoading(true).failed(ApiException.Offline()) as DataLoadState.Content
        assertEquals("visible", offline.value)
        assertTrue(offline.awaitsDock)
        assertEquals(SnapshotAge(200, 200, partial = false, refreshFailed = false, from = "a", to = "b"), offline.snapshotAge(false))

        val rejected = visible.startLoading(true).failed(ApiException.Server(500, "")) as DataLoadState.Content
        assertFalse(rejected.awaitsDock)
        assertEquals(true, rejected.snapshotAge(false)?.refreshFailed)
    }

    @Test
    fun cachedResponseDoesNotReplaceVisibleDataOfTheSameAge() {
        val cached = network.copy(fromCache = true)
        val kept = visible.startLoading(true).loaded("cached", listOf(cached)) as DataLoadState.Content
        assertEquals("visible", kept.value)
        assertTrue(kept.awaitsDock)

        val fresh = kept.startLoading(true).loaded("fresh", listOf(network.copy(capturedAt = 300))) as DataLoadState.Content
        assertEquals("fresh", fresh.value)
        assertFalse(fresh.awaitsDock)
        assertNull(fresh.snapshotAge(false))
    }

    @Test
    fun partsOfDifferentAgeAreReportedSeparatelyFromCurrentOnes() {
        val cached = DataSnapshot(capturedAt = 50, fromCache = true)
        val mixed = DataLoadState.Content("mixed", listOf(network, cached, cached.copy(capturedAt = 80)))
        val age = requireNotNull(mixed.snapshotAge(false))
        assertEquals(50L to 80L, age.oldest to age.newest)
        assertTrue(age.partial)

        val unreachable = requireNotNull(mixed.snapshotAge(dockUnreachable = true))
        assertEquals(50L to 200L, unreachable.oldest to unreachable.newest)
        assertFalse(unreachable.partial)
    }
}
