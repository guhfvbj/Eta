package io.github.mangi.eta.data.db

import androidx.sqlite.db.SupportSQLiteDatabase

/** Reconcile official, fork v37/v38 and legacy fork v31/v32 schemas inside Room's upgrade transaction. */
internal object ForkSchemaMigration {
    private fun SupportSQLiteDatabase.columns(table: String): Set<String> =
        query("PRAGMA table_info($table)").use { cursor ->
            val name = cursor.getColumnIndexOrThrow("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }

    fun ensureSources(db: SupportSQLiteDatabase) {
        if ("sources_json" !in db.columns("conversation_messages")) {
            db.execSQL("ALTER TABLE conversation_messages ADD COLUMN sources_json TEXT NOT NULL DEFAULT '[]'")
        }
    }

    fun ensureProjects(db: SupportSQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS projects (
                id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, instructions TEXT NOT NULL,
                working_dir_kind TEXT NOT NULL DEFAULT 'none', working_dir_path TEXT,
                created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)"""
        )
        if ("project_id" !in db.columns("conversations")) {
            db.execSQL("ALTER TABLE conversations ADD COLUMN project_id TEXT")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS index_conversations_project_id ON conversations (project_id)")
    }

    fun ensureOutputOverride(db: SupportSQLiteDatabase) {
        if ("max_output_tokens_override" !in db.columns("provider_models")) {
            db.execSQL("ALTER TABLE provider_models ADD COLUMN max_output_tokens_override INTEGER")
        }
    }

    fun reconcile(db: SupportSQLiteDatabase) {
        // The v4.0.1 fork already used user_version 37 and skips the official 36 -> 37 step.
        ensureOutputOverride(db)
        val hadKind = "kind" in db.columns("conversations")
        val messageColumns = db.columns("conversation_messages")
        val legacyMessages = messageColumns.any { it in setOf("origin", "origin_label", "proactive_meta_json") }
        val legacyResults = db.columns("runtime_results").any { it in setOf("origin", "origin_label", "proactive_meta_json") }
        val hadRuntimeState = "runtime_state_json" in db.columns("conversation_context_checkpoints")
        val hasOpenViking = db.columns("openviking_sessions").isNotEmpty()
        val fork31 = "sources_json" !in messageColumns && (hadRuntimeState || hasOpenViking)

        ensureSources(db)
        ensureProjects(db)
        OpenVikingSchema.create(db)
        if (!hadRuntimeState) {
            db.execSQL("ALTER TABLE conversation_context_checkpoints ADD COLUMN runtime_state_json TEXT NOT NULL DEFAULT ''")
        }
        // Fork v37 has already calibrated these defaults. Preserve all of its model settings.
        if ((!hasOpenViking && !hadRuntimeState) || fork31 || hadKind) db.execSQL(
            "UPDATE provider_models SET context_window = 131072 WHERE is_built_in = 1 " +
                "AND id IN ('builtin-deepseek-flash', 'builtin-deepseek-v4-pro', 'builtin-bailian-deepseek-v4-1-flash') " +
                "AND context_window IN (1048576, 1000000)"
        )

        db.execSQL("DROP TABLE IF EXISTS proactive_runs")
        db.execSQL("DROP TABLE IF EXISTS proactive_goals")
        if (hadKind || legacyMessages || legacyResults || fork31) {
            val obsolete = "id = 'personal-assistant'" + if (hadKind) " OR kind = 'personal_assistant'" else ""
            val ids = "SELECT id FROM conversations WHERE $obsolete"
            // Explicit deletes also work with foreign_keys off. Cleanup triggers own the chunks.
            db.execSQL("DELETE FROM conversation_state WHERE selected_conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversation_messages WHERE conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversation_context_checkpoints WHERE conversation_id IN ($ids)")
            db.execSQL("DELETE FROM conversations WHERE $obsolete")
        }

        // Dropping the parent while its children still exist would cascade even inside
        // a transaction. Stage the children first, without foreign keys or triggers.
        // All payloads stay in SQLite, including rows too large for a CursorWindow.
        if (hadKind || legacyMessages) db.stage("conversation_messages")
        if (hadKind) {
            db.stage("conversation_context_checkpoints")
            db.stage("conversations")
            db.restore("conversations", CONVERSATIONS)
            ensureProjects(db)
            db.restore("conversation_context_checkpoints", CHECKPOINTS)
        }
        if (hadKind || legacyMessages) {
            db.restore("conversation_messages", MESSAGES)
            db.execSQL("CREATE INDEX index_conversation_messages_conversation_id ON conversation_messages (conversation_id)")
            db.execSQL(
                "CREATE UNIQUE INDEX index_conversation_messages_conversation_id_sort_index " +
                    "ON conversation_messages (conversation_id, sort_index)"
            )
        }
        if (legacyResults) {
            db.stage("runtime_results")
            db.restore("runtime_results", RESULTS)
        }
    }

    private fun SupportSQLiteDatabase.stage(table: String) {
        execSQL("CREATE TABLE eta38_$table AS SELECT * FROM $table")
        execSQL("DROP TABLE $table")
    }

    private fun SupportSQLiteDatabase.restore(table: String, schema: String) {
        execSQL(schema)
        // Select by the new column names. Upgraded and fresh installations differ in physical order.
        val fields = columns(table).joinToString(", ")
        execSQL("INSERT INTO $table ($fields) SELECT $fields FROM eta38_$table")
        execSQL("DROP TABLE eta38_$table")
    }

    private const val CONVERSATIONS = """CREATE TABLE conversations (
        id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, thinking_enabled INTEGER NOT NULL,
        reasoning_effort TEXT NOT NULL DEFAULT 'default', history_json TEXT NOT NULL,
        applied_runtime_run_ids_json TEXT NOT NULL, roleplay_json TEXT NOT NULL DEFAULT '',
        revisions_json TEXT NOT NULL DEFAULT '', created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL,
        model_id TEXT, is_pinned INTEGER NOT NULL DEFAULT 0, project_id TEXT)"""

    private const val CHECKPOINTS = """CREATE TABLE conversation_context_checkpoints (
        conversation_id TEXT NOT NULL PRIMARY KEY, history_json TEXT NOT NULL,
        journal_json TEXT NOT NULL DEFAULT '', runtime_state_json TEXT NOT NULL DEFAULT '',
        FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)"""

    private const val MESSAGES = """CREATE TABLE conversation_messages (
        id TEXT NOT NULL PRIMARY KEY, conversation_id TEXT NOT NULL, sort_index INTEGER NOT NULL,
        type TEXT NOT NULL, content TEXT NOT NULL, images_json TEXT NOT NULL, is_edited INTEGER NOT NULL DEFAULT 0,
        render_markdown INTEGER, context_tokens INTEGER, input_tokens INTEGER, output_tokens INTEGER,
        reasoning_tokens INTEGER, cached_tokens INTEGER, cache_write_tokens INTEGER, compaction_archive_id TEXT,
        step_count INTEGER, llm_ms INTEGER, tool_ms INTEGER, ttft_ms INTEGER, ttft_steps INTEGER,
        decode_ms INTEGER, decode_tokens INTEGER, elapsed_seconds INTEGER, tool_name TEXT, tool_status TEXT,
        arguments_summary TEXT, result_summary TEXT, image_count INTEGER NOT NULL, tools_json TEXT NOT NULL,
        sources_json TEXT NOT NULL DEFAULT '[]',
        FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON UPDATE NO ACTION ON DELETE CASCADE)"""

    private const val RESULTS = """CREATE TABLE runtime_results (
        run_id TEXT NOT NULL PRIMARY KEY, handoff_id TEXT NOT NULL, handoff_source TEXT NOT NULL,
        handoff_payload TEXT NOT NULL, dismiss_entry_surface INTEGER NOT NULL, ok INTEGER NOT NULL,
        content TEXT NOT NULL, error TEXT, reasoning_content TEXT NOT NULL, transcript_json TEXT NOT NULL,
        context_snapshot_json TEXT NOT NULL DEFAULT '', operation TEXT NOT NULL DEFAULT 'chat',
        rewrite_target_message_id TEXT, created_at INTEGER NOT NULL)"""
}
