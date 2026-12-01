package io.github.mangi.eta.agent.proactive

import androidx.room.Room
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.ConversationMessageEntity
import io.github.mangi.eta.data.model.PersonalAssistantSession
import io.github.mangi.eta.data.db.ProactiveGoalEntity
import io.github.mangi.eta.data.db.ProactiveRunEntity
import io.github.mangi.eta.data.model.ProactiveGoalStatus
import io.github.mangi.eta.data.model.ProactiveGoalStep
import io.github.mangi.eta.data.model.ProactiveMessageMeta
import io.github.mangi.eta.data.model.ProactiveRunStatus
import io.github.mangi.eta.data.model.ProactiveSettings
import io.github.mangi.eta.data.model.ProactiveTurnOrigin
import io.github.mangi.eta.data.model.ProactivityLevel
import io.github.mangi.eta.data.model.RoutineMeta
import io.github.mangi.eta.data.repository.ProactiveGoalRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProactiveTurnPostProcessorTest {
    @Test
    fun goalCheckPersistsAttentionOnlyForItsOwnActiveGoalAndSurfacesItDespiteQuiet() = runBlocking {
        withDatabase { database ->
            val dao = database.proactiveDao()
            val settings = ProactiveSettings(proactivityLevel = ProactivityLevel.LOW)
            val steps = ProactiveGoalRepository.encodeSteps(listOf(ProactiveGoalStep("Check availability")))
            val requested = ProactiveGoalEntity("mine", "Release", stepsJson = steps,
                nextCheckAt = 1200, createdAt = 100, updatedAt = 100)
            val unrelated = requested.copy(id = "other", title = "Unrelated")
            dao.saveGoal(requested)
            dao.saveGoal(unrelated)
            val output = """
                [quiet]
                ```eta-goal-update
                {"goal_id":"other","progress":100,"status":"done","note":"Wrong goal"}
                ```
                ```nanomuse-goal-update
                {"goal_id":"mine","progress":42,"status":"attention","note":"A dependency is blocked","completed_steps":[1,2]}
                ```
                ```eta-goal
                {"title":"Unrequested goal","steps":["Check"]}
                ```
            """.trimIndent()
            val meta = ProactiveTurnPostProcessor.process(
                database, settings, "run", output, ProactiveTurnOrigin.GOAL_CHECK, "mine", now = 1000,
            )
            val card = meta.goalUpdates.single()
            assertEquals("Release", card.goalTitle)
            assertEquals(ProactiveGoalStatus.ATTENTION, card.status)
            assertEquals(listOf(1), card.completedSteps)
            assertTrue(meta.goalsCreated.isEmpty())
            assertEquals(unrelated, dao.goal("other"))
            val updated = requireNotNull(dao.goal("mine"))
            assertEquals(ProactiveGoalStatus.ATTENTION, updated.status)
            assertEquals(42, updated.progress)
            assertEquals("A dependency is blocked", updated.lastNote)
            assertTrue(ProactiveGoalRepository.steps(updated).single().completed)
            assertEquals(setOf("mine", "other"), dao.activeGoals().map { it.id }.toSet())
            assertFalse(ProactiveRunner.shouldSuppressDelivery("", meta, quiet = true, allowQuiet = true, silent = false))

            dao.saveGoal(updated.copy(status = ProactiveGoalStatus.PAUSED))
            val paused = ProactiveTurnPostProcessor.process(
                database, settings, "other-run", output, ProactiveTurnOrigin.GOAL_CHECK, "mine", now = 1100,
            )
            assertTrue(paused.isEmpty)
            assertEquals(ProactiveGoalStatus.PAUSED, dao.goal("mine")?.status)
            assertEquals(listOf("other"), dao.activeGoals().map { it.id })
        }
    }

    @Test
    fun routineMetadataAloneCannotDeliverBlankOutput() {
        val meta = ProactiveMessageMeta(routine = RoutineMeta("routine", "Nightly summary"))
        assertTrue(ProactiveRunner.shouldSuppressDelivery(" \n", meta, quiet = false, allowQuiet = false, silent = false))
        assertFalse(ProactiveRunner.shouldSuppressDelivery("New result", meta, quiet = false, allowQuiet = true, silent = false))
    }

    @Test
    fun runHistoryRetainsOnlyTheMostRecentTwoHundredRows() = runBlocking {
        withDatabase { database ->
            val dao = database.proactiveDao()
            for (index in 0..204) {
                dao.saveRun(ProactiveRunEntity("run-$index", "feed", "feed", "Feed",
                    status = ProactiveRunStatus.DELIVERED.wireValue, startedAt = index.toLong()))
            }
            val rows = dao.observeRuns(300).first()
            assertEquals((204 downTo 5).map { "run-$it" }, rows.map { it.id })
            assertNull(dao.run("run-4"))
        }
    }

    @Test
    fun reviewedDeliveryReturnsAnEventVetoDoesNotAndHumanReplyReopensDuplicate() = runBlocking {
        withDatabase { database ->
            val origin = ProactiveTurnOrigin.HEARTBEAT
            val id = PersonalAssistantSession.CONVERSATION_ID
            val now = 1_800_000_000_000L
            val settings = ProactiveSettings(quietHoursEnabled = false)
            val text = "The appointment moved to Room 3."
            val draft = ProactiveDeliveryPipeline.Outcome.Ready(text, ProactiveMessageMeta())
            suspend fun commit(name: String, time: Long, outcome: ProactiveDeliveryPipeline.Outcome.Ready = draft,
                               busy: Boolean = false) =
                ProactiveRunner.commitDelivery(database,
                    ProactiveRunEntity(name, origin.wireValue, "heartbeat", "Heartbeat", modelLabel = "cheap → main",
                        status = ProactiveRunStatus.RUNNING.wireValue, startedAt = time),
                    origin, settings, outcome, outcome.content, quiet = false, allowQuiet = true, silent = false,
                    noChange = false, now = time, automaticHeartbeat = true, chatCooldown = { busy })

            val event = requireNotNull(commit("approved", now))
            val messages = database.conversationDao().proactiveDeliveryRows(id, 0)
            assertEquals(listOf("job_notice", "assistant"), messages.map { it.type })
            assertEquals(text, messages.single { it.id == event.messageId }.content)
            assertEquals("cheap → main", database.proactiveDao().run("approved")?.modelLabel)
            assertEquals(ProactiveRunStatus.DELIVERED.wireValue, database.proactiveDao().run("approved")?.status)
            assertEquals(1, database.conversationDao().unansweredProactiveCount(id))

            val veto = draft.copy(content = "", forceQuiet = true, quietSummary = "主模型复核后静默拦截")
            assertNull(commit("vetoed", now + 1, veto))
            assertEquals(ProactiveRunStatus.QUIET.wireValue, database.proactiveDao().run("vetoed")?.status)
            assertEquals("主模型复核后静默拦截", database.proactiveDao().run("vetoed")?.summary)
            assertNull(database.proactiveDao().run("vetoed")?.mergedMessageId)
            assertNull(commit("duplicate", now + 300_000))
            assertEquals("与近期已提醒内容重复，已静默去重", database.proactiveDao().run("duplicate")?.summary)
            assertEquals(2, database.conversationDao().proactiveDeliveryRows(id, 0).size)

            val conversation = database.conversationDao()
            conversation.insertMessages(listOf(ConversationMessageEntity("reply", id, conversation.nextMessageIndex(id),
                "user", "Please follow up on the room.")))
            assertEquals(0, conversation.unansweredProactiveCount(id))
            assertNull(commit("busy", now + 400_000, busy = true))
            assertTrue(commit("follow-up", now + 1_000_000) != null)
            assertEquals(1, conversation.unansweredProactiveCount(id))
        }
    }

    private suspend fun withDatabase(block: suspend (EtaDatabase) -> Unit) {
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), EtaDatabase::class.java).build()
        try {
            block(database)
        } finally {
            database.close()
        }
    }
}
