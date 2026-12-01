package io.github.mangi.eta.agent.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NotificationListenerRecoveryTest {
    @Test
    fun componentIsExportedOnlyBehindThePrivilegedBindPermission() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first(File::isFile)
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(manifest)
        val services = doc.getElementsByTagName("service")
        val ns = "http://schemas.android.com/apk/res/android"
        val listener = (0 until services.length).map { services.item(it) as Element }.single {
            it.getAttributeNS(ns, "name") == ".agent.device.AgentNotificationHistoryService"
        }
        assertEquals("true", listener.getAttributeNS(ns, "exported"))
        assertEquals("android.permission.BIND_NOTIFICATION_LISTENER_SERVICE", listener.getAttributeNS(ns, "permission"))
    }

    @Test
    fun toggleRequiresGrantWaitAndCooldownAndStopsOnConnect() {
        val asked = 1_000_000L
        val after = asked + NotificationListenerRecovery.BIND_GRACE_MS
        assertTrue(NotificationListenerRecovery.canToggle(true, false, asked, 0, after))
        assertFalse(NotificationListenerRecovery.canToggle(false, false, asked, 0, after))
        assertFalse(NotificationListenerRecovery.canToggle(true, true, asked, 0, after))
        assertFalse(NotificationListenerRecovery.canToggle(true, false, asked, 0, after - 1))
        assertFalse(NotificationListenerRecovery.canToggle(true, false, 0, 0, after))
        assertFalse(NotificationListenerRecovery.canToggle(true, false, asked, after - 1, after))
        assertTrue(NotificationListenerRecovery.canToggle(true, false, asked,
            after - NotificationListenerRecovery.TOGGLE_COOLDOWN_MS, after))
    }
}
