package io.github.mangi.eta.data.db

import androidx.room.Dao
import androidx.room.ColumnInfo
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

internal data class ProactiveGoalPatrolRow(
    val id: String, val title: String, val status: String, val progress: Int,
    @ColumnInfo(name = "due_date") val dueDate: String?,
    @ColumnInfo(name = "next_check_at") val nextCheckAt: Long?,
)

/** 助理目标与运行记录的 Room 入口。 */
@Dao
internal interface ProactiveDao {
    @Query("SELECT * FROM proactive_goals ORDER BY created_at DESC, id")
    fun observeGoals(): Flow<List<ProactiveGoalEntity>>

    @Query("SELECT * FROM proactive_goals WHERE enabled = 1 AND status IN ('active', 'attention') ORDER BY next_check_at, id")
    suspend fun activeGoals(): List<ProactiveGoalEntity>

    @Query("SELECT COUNT(*) FROM proactive_goals WHERE enabled = 1 AND status IN ('active', 'attention')")
    suspend fun activeGoalCount(): Int

    @Query(
        """SELECT id, substr(title, 1, 120) AS title, status, progress, due_date, next_check_at
           FROM proactive_goals WHERE enabled = 1 AND status IN ('active', 'attention')
           ORDER BY CASE WHEN status = 'attention' OR due_date <= :dueThrough OR next_check_at <= :now
             THEN 0 ELSE 1 END, id LIMIT 64""",
    )
    suspend fun patrolGoals(now: Long, dueThrough: String): List<ProactiveGoalPatrolRow>

    @Query("SELECT * FROM proactive_goals WHERE id = :id")
    suspend fun goal(id: String): ProactiveGoalEntity?

    @Upsert
    suspend fun saveGoal(goal: ProactiveGoalEntity)

    @Query("DELETE FROM proactive_goals WHERE id = :id")
    suspend fun deleteGoal(id: String)

    @Query("SELECT * FROM proactive_runs ORDER BY started_at DESC, id LIMIT :limit")
    fun observeRuns(limit: Int): Flow<List<ProactiveRunEntity>>

    @Query("SELECT * FROM proactive_runs WHERE origin = :origin AND finished_at <= :now ORDER BY finished_at DESC, id DESC LIMIT 1")
    suspend fun latestFinishedRun(origin: String, now: Long): ProactiveRunEntity?

    @Query("SELECT r.* FROM proactive_runs r JOIN conversation_messages m ON m.id = r.merged_message_id " +
        "WHERE m.conversation_id = :conversationId AND r.status = 'delivered' AND r.finished_at BETWEEN :since AND :now " +
        "AND (NOT :unansweredOnly OR m.sort_index > COALESCE((SELECT MAX(sort_index) FROM conversation_messages " +
        "WHERE conversation_id = :conversationId AND type = 'user' AND origin = 'human'), -1)) " +
        "ORDER BY r.finished_at DESC, r.id DESC LIMIT :limit")
    suspend fun recentDeliveries(conversationId: String, since: Long, now: Long, unansweredOnly: Boolean, limit: Int): List<ProactiveRunEntity>

    @Query("SELECT * FROM proactive_runs WHERE id = :id")
    suspend fun run(id: String): ProactiveRunEntity?

    @Query("UPDATE proactive_runs SET status = 'failed', summary = :summary, finished_at = :now WHERE status = 'running'")
    suspend fun failInterruptedRunRows(summary: String, now: Long)

    @androidx.room.Transaction
    suspend fun failInterruptedRuns(summary: String, now: Long) {
        failInterruptedRunRows(summary, now)
        pruneRuns()
    }

    @Query("DELETE FROM proactive_runs WHERE id NOT IN (" +
        "SELECT id FROM proactive_runs ORDER BY started_at DESC, id DESC LIMIT 200)")
    suspend fun pruneRuns()

    @Upsert
    suspend fun saveRunRow(run: ProactiveRunEntity)

    @androidx.room.Transaction
    suspend fun saveRun(run: ProactiveRunEntity) {
        saveRunRow(run)
        pruneRuns()
    }
}
