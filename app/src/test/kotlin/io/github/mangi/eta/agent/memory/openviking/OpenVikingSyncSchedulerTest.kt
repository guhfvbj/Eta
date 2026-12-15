package io.github.mangi.eta.agent.memory.openviking

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PersistableBundle
import io.github.mangi.eta.data.repository.OpenVikingPayloadCipher
import io.github.mangi.eta.data.repository.OpenVikingSecretsUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OpenVikingSyncSchedulerTest {
    @Test fun replacesPendingJobWhenMeteredPolicyChangesEvenIfDueTimeDoesNotMoveEarlier() {
        val app = RuntimeEnvironment.getApplication()
        val scheduler = app.getSystemService(JobScheduler::class.java)!!
        val jobId = OpenVikingSyncScheduler.JOB_ID
        val now = 1_000_000L
        val legacyDue = now + 1_000L
        val due = legacyDue + 1_000L
        val legacy = JobInfo.Builder(jobId, ComponentName(app, OpenVikingSyncJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
            .setMinimumLatency(legacyDue - now)
            .setPersisted(true)
            .setExtras(PersistableBundle().apply {
                putString("connection", "fixture")
                putLong("due_at", legacyDue)
            })
            .build()
        assertEquals(JobScheduler.RESULT_SUCCESS, scheduler.schedule(legacy))

        OpenVikingSyncScheduler.scheduleIfNeeded(app, scheduler, "fixture", due, now, force = false, allowMeteredSync = true)
        val meteredJob = scheduler.getPendingJob(jobId)!!
        assertTrue(meteredJob.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(meteredJob.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))

        val later = due + 1_000L
        OpenVikingSyncScheduler.scheduleIfNeeded(app, scheduler, "fixture", later, now, force = false, allowMeteredSync = true)
        assertEquals(due, scheduler.getPendingJob(jobId)!!.extras.getLong("due_at"))

        OpenVikingSyncScheduler.scheduleIfNeeded(app, scheduler, "fixture", later, now, force = false, allowMeteredSync = false)
        assertTrue(scheduler.getPendingJob(jobId)!!.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    @Test fun networkGuardAllowsValidatedCellularOnlyWhenMeteredSyncIsEnabled() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(ConnectivityManager::class.java)!!
        val network = manager.activeNetwork!!
        val capabilities = manager.getNetworkCapabilities(network)!!
        assertTrue(capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))
        val shadow = shadowOf(capabilities)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)

        assertTrue(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = true))
        assertFalse(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = false))

        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        assertTrue(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = false))

        shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        assertFalse(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = true))
        shadow.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        shadow.removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        assertFalse(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = true))
        shadowOf(manager).setActiveNetworkInfo(null)
        assertFalse(OpenVikingSyncScheduler.networkAllowed(app, allowMeteredSync = true))
    }

    @Test fun plansUploadIdleCommitAndSparseTaskPollingThenStopsWhenIdle() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            assertNull(OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.add()
            assertEquals(f.clock.get() + 1000, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            val api = FakeOpenVikingApi()
            f.coordinator.sync(f.settings, api)
            val session = f.database.openVikingDao().sessions(f.connection).single()
            assertEquals(session.lastAppendAt + f.settings.idleCommitMinutes * 60_000L,
                OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.coordinator.sync(f.settings, api, force = true)
            val operation = f.database.openVikingDao().activeOperations(f.connection).single()
            assertEquals(operation.nextAttemptAt, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.clock.set(operation.nextAttemptAt + 1)
            f.coordinator.sync(f.settings, api, pollOnly = true)
            assertNull(OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
        }
    }
    @Test fun transientServerErrorSchedulesRetryEvenIfTheWriteMayHaveArrived() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            f.add()
            val api = FakeOpenVikingApi().apply {
                batchFailure = OpenVikingApiException(OpenVikingErrorCode.PROTOCOL_ERROR, 500, mayHaveReachedServer = true)
            }
            f.coordinator.sync(f.settings, api)
            assertEquals(f.clock.get() + 60_000L, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            api.batchFailure = null
            f.clock.addAndGet(60_000L)
            assertEquals(OpenVikingSyncOutcome.SYNCED, f.coordinator.sync(f.settings, api))
            assertEquals(2, api.batches.get())
        }
    }

    @Test fun authAndPermanentProtocolErrorsKeepTheRetryPaused() = runBlocking(Dispatchers.IO) {
        for (failure in listOf(
            OpenVikingApiException(OpenVikingErrorCode.AUTH_FAILED, 401),
            OpenVikingApiException(OpenVikingErrorCode.PROTOCOL_ERROR, 422),
        )) {
            OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
                f.add()
                val api = FakeOpenVikingApi().apply { batchFailure = failure }
                f.coordinator.sync(f.settings, api)
                assertEquals("RETRY", f.outbox.dao.activeOperations(f.connection).single().state)
                assertEquals(failure.code.name, f.outbox.dao.syncState(f.connection)!!.pausedReason)
                f.clock.addAndGet(60_000L)
                assertNull(OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get(), force = true))
                assertEquals(OpenVikingSyncOutcome.PAUSED, f.coordinator.sync(f.settings, api, force = true))
                assertEquals(1, api.batches.get())
            }
        }
    }
    @Test fun missingPayloadKeyPausesBackgroundWorkAndPreservesPendingCiphertext() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            f.add()
            val session = f.database.openVikingDao().sessions(f.connection).single()
            f.database.openVikingDao().updateSession(session.copy(remoteCreated = true))
            val unavailable = object : OpenVikingPayloadCipher {
                override fun encrypt(plaintext: ByteArray, aad: String): ByteArray = error("Not used")
                override fun decrypt(ciphertext: ByteArray, aad: String): ByteArray = throw OpenVikingSecretsUnavailable()
            }
            try {
                OpenVikingSyncCoordinator(OpenVikingOutboxRepository(f.database, unavailable, f.clock::get), f.clock::get)
                    .sync(f.settings, FakeOpenVikingApi())
                fail("Missing payload key must be surfaced")
            } catch (_: OpenVikingSecretsUnavailable) { }
            assertEquals("ENCRYPTION_UNAVAILABLE", f.database.openVikingDao().syncState(f.connection)!!.pausedReason)
            assertNull(OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            assertTrue(f.database.openVikingDao().pending(session.id).single().payloadCipher.isNotEmpty())
        }
    }
    @Test fun interruptedSendingOperationWakesAfterLeaseThenRetriesAfterBackoff() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            f.add()
            val session = f.database.openVikingDao().sessions(f.connection).single()
            f.outbox.dao.updateSession(session.copy(remoteCreated = true))
            assertTrue(f.outbox.acquireLease(f.connection, "crashed-worker"))
            f.outbox.claimBatch(session)
            val lease = f.database.openVikingDao().syncState(f.connection)!!.leaseUntil
            assertEquals(lease + 1_000, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.clock.set(lease + 1_000)
            val api = FakeOpenVikingApi()
            assertEquals(OpenVikingSyncOutcome.WAITING, f.coordinator.sync(f.settings, api))
            assertEquals(0, api.batches.get())
            val due = f.clock.get() + 60_000L
            assertEquals(due, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.clock.set(due)
            assertEquals(OpenVikingSyncOutcome.SYNCED, f.coordinator.sync(f.settings, api))
            assertEquals(1, api.uploaded.size)
        }
    }

    @Test fun legacyCommitAloneWakesImmediatelyAndContinuesThroughExtraction() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            f.add()
            val api = FakeOpenVikingApi()
            f.coordinator.sync(f.settings, api)
            val dao = f.outbox.dao
            val commit = f.outbox.claimCommit(dao.sessions(f.connection).single())
            dao.updateOperation(commit.copy(state = "UNCERTAIN", nextAttemptAt = Long.MAX_VALUE))
            assertEquals(f.clock.get() + 1_000L, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            assertEquals(OpenVikingSyncOutcome.WAITING, f.coordinator.sync(f.settings, api))
            assertEquals(1, api.commits.get())
            assertEquals("POLLING", dao.activeOperations(f.connection).single().state)
            f.clock.addAndGet(10_000L)
            f.coordinator.sync(f.settings, api)
            assertEquals(1L, dao.sessions(f.connection).single().extractedSeq)
            assertNull(OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
        }
    }

    @Test fun recoveredCreateBehindAnEarlierRetryDoesNotCauseRepeatedWakeups() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            f.add()
            val dao = f.outbox.dao
            val first = f.outbox.claimCreate(dao.sessions(f.connection).single())
            f.outbox.fail(first, OpenVikingApiException(OpenVikingErrorCode.NETWORK_ERROR))
            val due = dao.activeOperations(f.connection).single().nextAttemptAt
            f.clock.incrementAndGet()
            f.outbox.enqueue(f.connection, "other", "m2", 1, AddMessageRequest("user", "Another turn", turnId = "m2"), 20)
            val second = f.outbox.claimCreate(dao.sessions(f.connection).single { it.id != first.sessionId })
            dao.updateOperation(second.copy(state = "UNCERTAIN"))

            assertEquals(f.clock.get() + 1_000L, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            val api = FakeOpenVikingApi()
            assertEquals(OpenVikingSyncOutcome.WAITING, f.coordinator.sync(f.settings, api))
            assertEquals(listOf("RETRY", "RETRY"), dao.activeOperations(f.connection).map { it.state })
            assertEquals(due, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.clock.set(due)
            assertEquals(OpenVikingSyncOutcome.SYNCED, f.coordinator.sync(f.settings, api))
            assertEquals(2, api.creates.get())
            assertEquals(2, api.uploaded.size)
        }
    }

    @Test fun oldestTurnDeadlineSurvivesARecentAppend() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            val settings = f.settings.copy(idleCommitMinutes = 1440)
            val api = FakeOpenVikingApi()
            val deadline = f.clock.get() + 24 * 60 * 60_000L
            f.add("old")
            f.coordinator.sync(settings, api)
            f.clock.addAndGet(23 * 60 * 60_000L)
            f.add("recent")
            f.coordinator.sync(settings, api)
            assertEquals(0, api.commits.get())
            assertEquals(deadline, OpenVikingSyncScheduler.nextDue(f.database, settings, f.clock.get()))
            f.clock.set(deadline)
            f.coordinator.sync(settings, api)
            assertEquals(1, api.commits.get())
            assertTrue(f.outbox.dao.uncommittedSessions(f.connection).isEmpty())
            assertTrue(f.outbox.dao.pendingSessions(f.connection).isEmpty())
        }
    }

    @Test fun skippedExplicitCommitKeepsItsWatermarkAndCoolsDownUntilRetry() = runBlocking(Dispatchers.IO) {
        OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
            val api = FakeOpenVikingApi()
            val skip = object : OpenVikingSyncApi by api {
                override fun commit(sessionId: String, request: CommitRequest) =
                    CommitResponse(status = "skipped", archived = false, reason = "no_messages")
            }
            f.add(priority = OpenVikingPriority.EXPLICIT)
            f.coordinator.sync(f.settings, skip)
            val dao = f.outbox.dao
            assertEquals(0L, dao.sessions(f.connection).single().archivedSeq)
            assertTrue(dao.activeOperations(f.connection).isEmpty())
            val due = f.clock.get() + 5 * 60_000L
            assertEquals(due, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get()))
            f.coordinator.sync(f.settings, api)
            assertEquals(0, api.commits.get())
            f.clock.set(due)
            f.coordinator.sync(f.settings, api)
            assertEquals(1, api.commits.get())
            assertEquals(1L, dao.sessions(f.connection).single().archivedSeq)
            assertEquals(1, api.uploaded.size)
        }
    }

    @Test fun newAppendOrManualSyncCanRetryASkippedExplicitCommitEarly() = runBlocking(Dispatchers.IO) {
        for (manual in listOf(false, true)) {
            OpenVikingTestFixture(RuntimeEnvironment.getApplication()).use { f ->
                val api = FakeOpenVikingApi()
                f.add(priority = OpenVikingPriority.EXPLICIT)
                f.coordinator.sync(f.settings, object : OpenVikingSyncApi by api {
                    override fun commit(sessionId: String, request: CommitRequest) = CommitResponse(status = "skipped")
                })
                f.clock.addAndGet(1_000)
                if (!manual) f.add("next")
                assertEquals(f.clock.get() + 1_000, OpenVikingSyncScheduler.nextDue(f.database, f.settings, f.clock.get(), force = manual))
                f.coordinator.sync(f.settings, api, force = manual)
                assertEquals(1, api.commits.get())
                assertEquals(if (manual) 1L else 2L, f.outbox.dao.sessions(f.connection).single().archivedSeq)
            }
        }
    }
}
