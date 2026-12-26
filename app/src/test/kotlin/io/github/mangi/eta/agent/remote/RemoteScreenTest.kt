package io.github.mangi.eta.agent.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RemoteScreenTest {
    @Test fun treeSkipsPasswordsAndInvalidBoundsBeforeApplyingLimit() {
        val xml = """<hierarchy>
            <node password="true" text="secret" bounds="[1,2][5,6]"/>
            <node text="hidden" bounds="[0,0][0,0]"/>
            <node clickable="true" text="Next" bounds="[20,40][60,80]"/>
            <node text="Another" bounds="[2,3][5,8]"/>
        </hierarchy>"""
        val nodes = RemoteScreen.parseNodes(xml.toByteArray(), 1)
        assertEquals(1, nodes.length())
        assertEquals(0, nodes.getJSONObject(0).getInt("index"))
        assertEquals("Next", nodes.getJSONObject(0).getString("text"))
        assertEquals("[40,60]", nodes.getJSONObject(0).getJSONArray("center").toString())
        assertFalse(nodes.toString().contains("secret"))
    }
}
