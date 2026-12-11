package dev.braincore.boss

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class DecisionsTest {
    private val home = "alex/brain"
    private val repos = listOf(TaskRepo("studio", "alex/studio"))

    // As task.sh decide writes it (MANUAL.md, "Decision feed").
    private val homeIndex = """
        {"v": 1, "decisions": [
          {"id": "20261211-d0287e", "date": "2026-12-11", "decision": "Decisions get their own feed",
           "why": "Runs show what agents did, not what was decided.", "by": "alex", "task": "109", "ws": ["core"],
           "recorded": "2026-12-11T11:01:10Z"},
          {"id": "20261201-aaaaaa", "date": "2026-12-01", "decision": "Cards stay under 150 words", "why": "Read on a phone.",
           "by": "agent:pm", "links": [{"label": "Card", "url": "https://github.com/alex/brain/issues/90"},
           {"label": "Local", "url": "file:///tmp/x"}], "recorded": "2026-12-01T09:00:00Z"},
          {"id": "", "date": "2026-12-01", "decision": "no id"},
          {"id": "20261130-bbbbbb", "date": "2026-11-30", "why": "no decision"}
        ]}
    """.trimIndent()

    private val studioIndex = """
        {"v": 1, "decisions": [
          {"id": "20261211-cccccc", "date": "2026-12-11", "decision": "Export renders in parallel chunks", "why": "Faster.",
           "by": "agent:autopilot", "task": "studio#38", "supersedes": "20261105-dddddd", "recorded": "2026-12-11T12:00:00Z"},
          {"id": "20261105-dddddd", "date": "2026-11-05", "decision": "Export renders in one pass", "why": "Simple.",
           "by": "sam", "task": 38, "recorded": "2026-11-05T10:00:00Z"}
        ]}
    """.trimIndent()

    private fun feed() = mergeDecisions(mapOf(home to readDecisionIndex(homeIndex, home), "alex/studio" to readDecisionIndex(studioIndex, "alex/studio")))

    @Test fun readsSkipsBrokenEntriesAndKeepsOnlyHttpsLinks() {
        val ds = readDecisionIndex(homeIndex, home)
        assertEquals(listOf("20261211-d0287e", "20261201-aaaaaa"), ds.map { it.id })
        assertEquals(listOf("Card"), ds[1].links.map { it.label })
        assertEquals(listOf("core"), ds[0].ws)
    }

    @Test fun mergesNewestFirstByDateThenRecorded() {
        assertEquals(listOf("20261211-cccccc", "20261211-d0287e", "20261201-aaaaaa", "20261105-dddddd"), feed().map { it.id })
        assertEquals(feed(), decisionsFromJson(decisionsJson(feed())))
    }

    @Test fun whoAgentsAndSupersededEntries() {
        val f = feed()
        assertEquals("PM agent", f[2].who())
        assertEquals("@alex", f[1].who())
        assertEquals("20261211-cccccc", replacements(f)["20261105-dddddd"]?.id)
        assertNull(replacements(f)["20261211-cccccc"])
    }

    @Test fun opensTheTaskInItsRepo() {
        val f = feed().associateBy { it.id }
        assertEquals("109", decisionTaskKey(f.getValue("20261211-d0287e"), home, repos))
        assertEquals("alex/studio#38", decisionTaskKey(f.getValue("20261211-cccccc"), home, repos))
        assertEquals("alex/studio#38", decisionTaskKey(f.getValue("20261105-dddddd"), home, repos)) // a bare number in JSON
        assertNull(decisionTaskKey(f.getValue("20261201-aaaaaa"), home, repos))
        assertEquals("studio#38", decisionWhere(f.getValue("20261211-cccccc"), "alex/studio#38"))
        assertEquals("brain #109", decisionWhere(f.getValue("20261211-d0287e"), "109"))
        assertEquals("brain", decisionWhere(f.getValue("20261201-aaaaaa"), null))
    }

    @Test fun filtersByWorkstreamAndWho() {
        val f = feed()
        assertEquals(listOf("studio"), decisionWorkstreams(f[0], home, repos))
        fun ids(filter: Set<String>, who: String = "all") = filterDecisions(f, filter, who, home, repos).map { it.id }
        assertEquals(listOf("20261211-cccccc", "20261105-dddddd"), ids(setOf("studio")))
        assertEquals(listOf("20261211-d0287e", "20261201-aaaaaa"), ids(setOf("-studio")))
        assertEquals(listOf("20261211-cccccc", "20261201-aaaaaa"), ids(emptySet(), "agents"))
        assertEquals(listOf("20261211-d0287e", "20261105-dddddd"), ids(emptySet(), "people"))
        assertTrue(ids(setOf("core"), "agents").isEmpty())
    }

    @Test fun showsAReadableDate() {
        assertEquals("11 Dec 2026", decisionDate("2026-12-11"))
        assertEquals("someday", decisionDate("someday"))
    }
}
