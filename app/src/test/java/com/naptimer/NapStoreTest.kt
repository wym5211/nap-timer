package com.naptimer

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34, 35])
class NapStoreTest {
    @Before
    fun setUp() = resetNapTestState(RuntimeEnvironment.getApplication())

    @After
    fun tearDown() = resetNapTestState(RuntimeEnvironment.getApplication())
    @Test
    fun scheduledPendingSessionCanRingAfterInterruptedSetup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val store = NapStore(context)
        store.prepare("pending-session", 20, false, "calm", 1_000L, 1_000L)

        assertFalse(store.claimAlarm("old-session"))
        assertTrue(store.claimAlarm("pending-session"))
        assertEquals(NapStatus.RINGING, store.current().status)
        assertFalse(store.claimAlarm("pending-session"))
    }

    @Test
    fun statusStoredByThePreviousVersionStillLoads() {
        // 1.1 之前写入的是小写名字，升级安装后不能把进行中的午睡读成空闲。
        assertEquals(NapStatus.ACTIVE, NapStatus.fromStored("active"))
        assertEquals(NapStatus.PENDING, NapStatus.fromStored("pending"))
        assertEquals(NapStatus.RINGING, NapStatus.fromStored("ringing"))
        assertEquals(NapStatus.IDLE, NapStatus.fromStored("idle"))
        assertEquals(NapStatus.IDLE, NapStatus.fromStored(null))
        assertEquals(NapStatus.IDLE, NapStatus.fromStored("something-else"))
    }

    @Test
    fun staleStopActionCannotEndTheCurrentSession() = runBlocking {
        val store = NapStore(RuntimeEnvironment.getApplication())
        store.prepare("current", 20, false, "calm", 1_000L, 1_000L)

        assertFalse(store.finish("old"))
        assertEquals("current", store.current().id)
        assertTrue(store.finish("current"))
        assertEquals(NapStatus.IDLE, store.current().status)
    }

    @Test
    fun activateAndRecoverRejectMismatchedIdOrStatusAndClampInputs() = runBlocking {
        val store = NapStore(RuntimeEnvironment.getApplication())
        store.prepare("s1", 999, true, "unknown-sound", 2_000L, 3_000L, bootCount = 7)
        val initial = store.current()
        assertEquals(NapMath.MAX_MINUTES, initial.minutes)
        assertEquals(SleepSound.CALM.id, initial.soundId)
        assertEquals(7, initial.bootCount)

        assertFalse(store.activate("other"))
        assertTrue(store.activate("s1"))
        assertFalse(store.activate("s1"))

        assertFalse(store.recover("other", 4_000L, 5_000L, bootCount = 8))
        assertTrue(store.recover("s1", 4_000L, 5_000L, bootCount = 8))
        val recovered = store.current()
        assertEquals(8, recovered.bootCount)
        assertEquals(4_000L, recovered.endElapsed)
    }
}
