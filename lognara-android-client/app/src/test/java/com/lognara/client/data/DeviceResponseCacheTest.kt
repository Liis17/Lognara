package com.lognara.client.data

import java.io.File
import java.security.MessageDigest
import java.security.ProviderException
import java.util.HexFormat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceResponseCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()
    private val cipher = TestResponseCipher()
    private val session = DeviceSession("https://dock.example", "lgd_secret", "device-1", "alice")
    private var clock = 1_800_000_000_000L
    private var limits = CacheLimits()
    private lateinit var directory: File
    private lateinit var cache: DeviceResponseCache

    @Before
    fun setUp() {
        directory = temporaryFolder.newFolder()
        cache = newCache()
    }

    @Test
    fun snapshotIsUnreadableOnDiskAndSurvivesRestart() = runBlocking<Unit> {
        cache.activate(session)
        write("logs", "секретное сообщение payments")
        write("logs-copy", "секретное сообщение payments")

        val files = files()
        assertEquals(2, files.size)
        files.forEach { file ->
            val raw = file.readBytes().toString(Charsets.UTF_8)
            assertFalse(raw.contains("payments") || raw.contains("lgd_secret") || file.name.contains("logs"))
        }
        val ivs = files.map { it.readBytes().take(12) }
        assertNotEquals(ivs[0], ivs[1])

        val restarted = newCache()
        restarted.activate(session)
        val restored = requireNotNull(restarted.read(session, "logs"))
        assertEquals("секретное сообщение payments", restored.body)
        assertEquals(clock, restored.capturedAt)
    }

    @Test
    fun snapshotCannotBeMovedToAnotherRequest() = runBlocking<Unit> {
        cache.activate(session)
        write("first", "one")
        val first = files().single()
        write("second", "two")
        val second = files().single { it != first }
        second.writeBytes(first.readBytes())

        assertNull(cache.read(session, "second"))
        assertFalse(second.exists())
        assertEquals("one", cache.read(session, "first")?.body)
    }

    @Test
    fun damagedAndTruncatedSnapshotsAreDeletedWithoutAffectingOthers() = runBlocking<Unit> {
        cache.activate(session)
        write("good", "good")
        val good = files().single()
        for (bytes in listOf(ByteArray(0), ByteArray(5), ByteArray(200))) {
            write("bad", "bad")
            files().single { it != good }.writeBytes(bytes)
            assertNull(cache.read(session, "bad"))
            assertEquals(listOf(good), files())
        }
        assertEquals("good", cache.read(session, "good")?.body)
    }

    @Test
    fun lostKeyDropsSnapshotsAndTheNextWriteWorks() = runBlocking<Unit> {
        cache.activate(session)
        write("logs", "old")
        cipher.clear()

        assertNull(cache.read(session, "logs"))
        assertTrue(files().isEmpty())
        write("logs", "new")
        assertEquals("new", cache.read(session, "logs")?.body)
    }

    @Test
    fun temporaryKeystoreFailureKeepsSnapshotAndNeverFallsBackToOpenText() = runBlocking<Unit> {
        cache.activate(session)
        write("logs", "old")
        cipher.failure = ProviderException("Keystore is busy")

        assertNull(cache.read(session, "logs"))
        write("other", "open")
        assertEquals(1, files().size)

        cipher.failure = null
        assertEquals("old", cache.read(session, "logs")?.body)
    }

    @Test
    fun openSnapshotsOfThisSessionAreEncryptedAndOthersAreDeleted() = runBlocking<Unit> {
        val open = openSnapshot(session, "logs", """{"body":"payments","requestBody":{"from":"x"}}""")
        open.setLastModified(clock - 5_000)
        openSnapshot(session, "broken", "{")
        openSnapshot(session.copy(token = "lgd_other"), "logs", """{"body":"foreign","requestBody":null}""")
        File(directory, "pending").writeText("payments")

        cache.activate(session)

        val migrated = files().single()
        assertFalse(migrated.readText().contains("payments"))
        val snapshot = requireNotNull(newCache().also { it.activate(session) }.read(session, "logs"))
        assertEquals("payments", snapshot.body)
        assertNotNull(snapshot.requestBody)
        assertEquals(clock - 5_000, snapshot.capturedAt)
    }

    @Test
    fun migrationInterruptedByKeystoreIsRepeatedOnTheNextStart() = runBlocking<Unit> {
        val open = openSnapshot(session, "logs", """{"body":"payments","requestBody":null}""")
        cipher.failure = ProviderException("Keystore is busy")
        cache.activate(session)
        assertTrue(open.exists())

        cipher.failure = null
        val restarted = newCache()
        restarted.activate(session)
        assertFalse(open.exists())
        assertEquals("payments", restarted.read(session, "logs")?.body)
    }

    @Test
    fun expiredSnapshotIsRejectedOnReadAndDuringCleanup() = runBlocking<Unit> {
        cache.activate(session)
        write("logs", "old")
        clock += 10_000
        assertEquals("old", cache.read(session, "logs")?.body)

        limits = CacheLimits(maxAgeMillis = 5_000)
        assertNull(cache.read(session, "logs"))
        assertTrue(files().isEmpty())

        write("logs", "new")
        clock += 6_000
        cache.trim()
        assertTrue(files().isEmpty())
    }

    @Test
    fun entryAndSizeLimitsKeepTheNewestSnapshots() = runBlocking<Unit> {
        cache.activate(session)
        repeat(130) {
            clock += 1_000
            write("request-$it", "body $it")
        }
        assertEquals(128, cache.usage().entries)
        assertNull(cache.read(session, "request-1"))
        assertEquals("body 129", cache.read(session, "request-129")?.body)

        limits = CacheLimits(maxBytes = files().maxOf(File::length) * 2)
        cache.trim()
        assertTrue(cache.usage().bytes <= limits.maxBytes)
        assertEquals("body 129", cache.read(session, "request-129")?.body)
        assertNull(cache.read(session, "request-100"))
    }

    @Test
    fun clearKeepsSessionButRejectsResponsesRequestedEarlier() = runBlocking<Unit> {
        cache.activate(session)
        val requestEpoch = cache.epoch
        write("logs", "old")
        cache.clear()
        assertEquals(CacheUsage(0, 0), cache.usage())

        cache.write(session, "logs", DeviceResponseSnapshot("late", null, clock), requestEpoch)
        assertNull(cache.read(session, "logs"))
        write("logs", "new")
        assertEquals("new", cache.read(session, "logs")?.body)
    }

    @Test
    fun signOutDeletesFilesAndKey() = runBlocking<Unit> {
        cache.activate(session)
        write("logs", "old")
        val requestEpoch = cache.epoch
        cache.activate(null)

        assertTrue(files().isEmpty())
        assertFalse(cipher.hasKey)
        cache.write(session, "logs", DeviceResponseSnapshot("late", null, clock), requestEpoch)
        assertTrue(files().isEmpty())

        val other = session.copy(token = "lgd_other", deviceId = "device-2")
        cache.activate(other)
        cache.write(session, "logs", DeviceResponseSnapshot("late", null, clock), cache.epoch)
        assertNull(cache.read(other, "logs"))
        assertTrue(files().isEmpty())
    }

    private fun newCache() = DeviceResponseCache(directory, cipher, { clock }) { limits }

    private suspend fun write(key: String, body: String) =
        cache.write(session, key, DeviceResponseSnapshot(body, null, clock), cache.epoch)

    private fun files(): List<File> = directory.listFiles().orEmpty().toList()

    /** Формат имени и содержимого версии 59dbadf. */
    private fun openSnapshot(session: DeviceSession, key: String, contents: String): File {
        val identity = buildJsonArray {
            add(JsonPrimitive(session.serverUrl))
            add(JsonPrimitive(session.deviceId))
            add(JsonPrimitive(session.token))
        }.toString()
        val scope = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()))
        return File(directory, "${scope}_$key").apply { writeText(contents) }
    }
}
