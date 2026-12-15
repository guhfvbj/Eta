package io.github.mangi.eta.ui.model

import android.app.Application
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.OpenVikingLocalStatus
import io.github.mangi.eta.data.model.OpenVikingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class OpenVikingSettingsUiStateTest {
    private val settings = OpenVikingSettings(enabled = true, baseUrl = "https://example.invalid", secretRevision = "fixture")

    @Test fun retryShowsTheFailureAndScheduleWhilePauseKeepsTheRepairHint() {
        val context = RuntimeEnvironment.getApplication()
        fun summary(status: OpenVikingLocalStatus, parent: Boolean = true) =
            openVikingSummaryText(context, settings, status, credentialAvailable = true, parentEnabled = parent)
        val retry = OpenVikingLocalStatus(queued = 3, lastError = "TIMEOUT", nextRetryAt = 1_000_000)
        val message = summary(retry)
        assertTrue(message.contains(context.getString(R.string.openviking_error_timeout)))
        assertTrue(message.contains(context.getString(R.string.openviking_status_retry, "").trim()))
        assertEquals(context.getString(R.string.openviking_status_parent_disabled), summary(retry, false))
        assertEquals(context.getString(R.string.openviking_status_error, context.getString(R.string.openviking_error_auth)),
            summary(retry.copy(lastError = "AUTH_FAILED", nextRetryAt = null)))
        assertEquals(context.getString(R.string.openviking_status_queued, 3), summary(OpenVikingLocalStatus(queued = 3)))
    }

    @Test fun syncAndRefreshRequireAnIdleSavedConfiguration() {
        val state = OpenVikingSettingsUiState(loaded = true, settings = settings)
        assertTrue(state.canSync)
        assertFalse(state.copy(dirty = true).canSync)
        assertFalse(state.copy(busy = true).canSync)
        assertFalse(state.copy(parentMemoryEnabled = false).canSync)
        assertFalse(state.copy(settings = settings.copy(enabled = false)).canSync)
    }
}
