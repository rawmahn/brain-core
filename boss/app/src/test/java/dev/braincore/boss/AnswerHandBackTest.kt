package dev.braincore.boss

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Answering a card from the app gives the task back to whoever asked it (MANUAL.md, "Handing off between people"). */
class AnswerHandBackTest {
    private val owner = "alex"
    private val collaborator = "jordan"

    private fun comment(id: Long, author: String, body: String) =
        Comment(id, author, body, "2026-11-05T10:0$id:00Z", "")

    private val card = "<!-- card -->\n### Which preset should be the default?\nContext: picking the default.\nOptions: Pop | Glide"

    @Test fun aCollaboratorsCardGoesBackToThem() {
        val comments = listOf(comment(1, owner, "Log: started"), comment(2, collaborator, card))
        assertEquals(collaborator, handBackTo(comments, owner))
        assertEquals(collaborator, handBackTo(comments, "ALEX")) // logins compare without case
    }

    @Test fun theOwnersAgentCardKeepsTheAssignees() {
        assertNull(handBackTo(listOf(comment(1, owner, card)), owner))
        assertNull(handBackTo(listOf(comment(1, "Alex", card)), owner))
    }

    @Test fun theLatestCardDecides() {
        val older = comment(1, collaborator, card)
        val newer = comment(2, owner, card)
        assertNull(handBackTo(listOf(older, newer), owner))
        assertEquals(collaborator, handBackTo(listOf(newer, older.copy(id = 3)), owner))
    }

    @Test fun nothingToHandBackWithoutACardAKnownOwnerOrAPerson() {
        assertNull(handBackTo(listOf(comment(1, collaborator, "just a note")), owner))
        assertNull(handBackTo(listOf(comment(1, collaborator, card)), ""))
        assertNull(handBackTo(listOf(comment(1, "github-actions[bot]", card)), owner))
    }

    /** Replies over a fake GitHub that serves [comments]; returns the requests and the JSON body of the PATCH. */
    private fun reply(comments: List<Comment>): Pair<List<Request>, JSONObject> = runBlocking {
        val issue = Issue(
            162, "Pick a preset", "Waiting on: Which preset should be the default?\n\nGoal: ...",
            listOf("input-needed", "p2"), "open", "2026-11-05T10:00:00Z", "", assignees = listOf(owner),
        )
        val requests = mutableListOf<Request>()
        var patch = JSONObject()
        val served = JSONArray(comments.map {
            JSONObject().put("id", it.id).put("user", JSONObject().put("login", it.author))
                .put("body", it.body).put("created_at", it.createdAt).put("html_url", "")
        })
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            if (request.method == "PATCH") patch = JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            val body = if (request.method == "GET") served.toString() else "{}"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody()).build()
        }.build()
        GitHub("token", "alex/studio", tag = "alex/studio", repoAlias = "studio", client = client)
            .reply(issue, answerComment("Which preset should be the default?", "Pop", ""), owner)
        requests to patch
    }

    @Test fun answeringACollaboratorsCardAssignsItBackInTheStatusWrite() {
        val (requests, patch) = reply(listOf(comment(1, collaborator, card)))
        assertEquals(listOf("GET", "POST", "PATCH"), requests.map { it.method })
        assertEquals("/repos/alex/studio/issues/162", requests.last().url.encodedPath)
        assertEquals(listOf("p2", "ready"), patch.getJSONArray("labels").let { a -> (0 until a.length()).map(a::getString) })
        assertEquals(listOf(collaborator), patch.getJSONArray("assignees").let { a -> (0 until a.length()).map(a::getString) })
        assertFalse(patch.getString("body").contains("Waiting on:"))
    }

    @Test fun answeringTheOwnersAgentCardLeavesTheAssignees() {
        val (requests, patch) = reply(listOf(comment(1, owner, card)))
        assertEquals(listOf("GET", "POST", "PATCH"), requests.map { it.method })
        assertEquals(listOf("p2", "ready"), patch.getJSONArray("labels").let { a -> (0 until a.length()).map(a::getString) })
        assertFalse(patch.has("assignees"))
    }
}
