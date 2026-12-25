package com.smithofbits.voxsmith.network

import com.smithofbits.voxsmith.core.TurnUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreviewPolicyTest {
    private fun messages(json: String): List<WireMessage> =
        parseMessagesPage("""{"data":[$json],"cursor":{"next":null}}""".toByteArray(Charsets.UTF_8)).messages

    private fun user(id: String = "msg_prompt_1") = """{"id":"$id","type":"user","text":"hello"}"""

    private fun assistant(
        id: String = "msg_a",
        content: String = """[{"type":"text","text":"Hi"}]""",
        completed: Boolean = false,
        finish: String? = null,
        extra: String = "",
    ): String = buildString {
        append("{\"id\":\"").append(id).append("\",\"type\":\"assistant\",\"time\":")
        append(if (completed) "{\"created\":1,\"completed\":2}" else "{\"created\":1}")
        if (finish != null) append(",\"finish\":\"").append(finish).append("\"")
        if (extra.isNotEmpty()) append(',').append(extra)
        append(",\"content\":").append(content).append("}")
    }

    private fun idle(outcome: String = "succeeded") = """{"id":"msg_idle_1","type":"idle","outcome":"$outcome"}"""

    private fun snap(vararg desc: String, promptId: String = "msg_prompt_1"): PreviewSnapshot =
        extractPreviewSnapshot(messages(desc.joinToString(",")), promptId)

    private fun textSnap(text: String, id: String = "msg_a") =
        snap(assistant(id = id, content = """[{"type":"text","text":"$text"}]"""), user())

    private fun exposed(text: String = "Hello"): PreviewPolicy {
        val policy = PreviewPolicy()
        assertNull(policy.onSnapshot(textSnap(text)))
        assertEquals(TurnUpdate.Preview(text), policy.onSnapshot(textSnap(text)))
        return policy
    }

    @Test
    fun confirmationRequiresMonotonicOrIdenticalSubsequentSample() {
        val policy = PreviewPolicy()
        assertNull(policy.onSnapshot(textSnap("Hel")))
        assertEquals(TurnUpdate.Preview("Hel"), policy.onSnapshot(textSnap("Hel")))
        assertNull(policy.onSnapshot(textSnap("Hello")))
        assertEquals(TurnUpdate.Preview("Hello"), policy.onSnapshot(textSnap("Hello")))
        assertNull(policy.onSnapshot(textSnap("Hello")))
        assertFalse(policy.shouldStop())
    }

    @Test
    fun revisionsInvalidateOnlyObsoleteExposedText() {
        val compatible = PreviewPolicy()
        assertNull(compatible.onSnapshot(textSnap("Hel")))
        assertEquals(TurnUpdate.Preview("Hel"), compatible.onSnapshot(textSnap("Hel")))
        assertNull(compatible.onSnapshot(textSnap("Helx")))
        assertNull(compatible.onSnapshot(textSnap("Hello")))
        assertTrue(compatible.shouldStop())
        assertNull(compatible.onFinal(true))

        val obsolete = exposed("Hello")
        assertEquals(TurnUpdate.Invalidated, obsolete.onSnapshot(textSnap("Help")))
        assertTrue(obsolete.shouldStop())
        assertNull(obsolete.onSnapshot(textSnap("Hello world")))
        assertNull(obsolete.onFinal(true))

        val whitespace = PreviewPolicy()
        assertNull(whitespace.onSnapshot(textSnap(" Hello ")))
        assertEquals(TurnUpdate.Preview(" Hello "), whitespace.onSnapshot(textSnap(" Hello ")))
        assertNull(whitespace.onSnapshot(PreviewSnapshot.FinishedMessage("msg_a", "Hello world")))
        assertNull(whitespace.onFinal(true))
    }

    @Test
    fun missingRemovedReplacedAndInvalidSnapshotsFreeze() {
        val invalidating = listOf(
            PreviewSnapshot.AnchorMissing,
            PreviewSnapshot.Waiting,
            PreviewSnapshot.Invalid,
            PreviewSnapshot.Pending("msg_a"),
            PreviewSnapshot.Text("msg_b", "Hello"),
            PreviewSnapshot.FinishedMessage("msg_b", "Hello"),
        )
        for (snapshot in invalidating) assertEquals(snapshot.toString(), TurnUpdate.Invalidated, exposed().onSnapshot(snapshot))

        val policy = PreviewPolicy()
        assertNull(policy.onSnapshot(PreviewSnapshot.AnchorMissing))
        assertNull(policy.onSnapshot(PreviewSnapshot.Waiting))
        assertFalse(policy.shouldStop())
        assertNull(policy.onSnapshot(textSnap("Hi")))
        assertEquals(TurnUpdate.Preview("Hi"), policy.onSnapshot(textSnap("Hi")))
    }

    @Test
    fun settledFinishedFallbackAndFinalCompatibility() {
        val compatibleSettled = exposed()
        assertNull(compatibleSettled.onSnapshot(PreviewSnapshot.Settled))
        assertTrue(compatibleSettled.shouldStop())
        assertNull(compatibleSettled.onFinal(true))

        val rawTailCorrected = exposed("Ready. Draft")
        assertNull(rawTailCorrected.onFinal(true))
        assertEquals("msg_a", exposed().exposedMessageId())

        val structurallyInvalid = exposed()
        assertEquals(TurnUpdate.Invalidated, structurallyInvalid.onFinal(false))

        val finished = exposed()
        assertNull(finished.onSnapshot(PreviewSnapshot.FinishedMessage("msg_a", "Hello world")))
        assertNull(finished.onFinal(true))

        val finishedReplaced = exposed()
        assertEquals(TurnUpdate.Invalidated, finishedReplaced.onSnapshot(PreviewSnapshot.FinishedMessage("msg_b", "Hello")))
        assertNull(finishedReplaced.onFinal(true))

        val compatibleFallback = exposed("Hel")
        compatibleFallback.fallback()
        assertTrue(compatibleFallback.shouldStop())
        assertNull(compatibleFallback.onSnapshot(textSnap("Hello")))
        assertNull(compatibleFallback.onFinal(true))

        val incompatibleFallback = exposed("Hel")
        incompatibleFallback.fallback()
        assertEquals(TurnUpdate.Invalidated, incompatibleFallback.onFinal(false))

        val disabled = exposed()
        assertEquals("msg_a", disabled.exposedMessageId())
        assertEquals(TurnUpdate.Invalidated, disabled.disable())
        assertNull(disabled.exposedMessageId())
        assertNull(disabled.disable())
    }

    @Test
    fun finalAssistantSafetyRejectsToolsRetryAndUnsafeShapes() {
        fun safe(json: String) = isPreviewSafeAssistant(messages(json).single())
        assertTrue(safe(assistant(completed = true, finish = "stop")))
        assertTrue(safe(assistant(completed = true, content = """[{"type":"reasoning","text":"think"},{"type":"text","text":"Done"}]""")))
        assertFalse(safe(assistant(completed = true, content = """[{"type":"text","text":"A"},{"type":"tool","id":"t","name":"b","state":{"status":"running","input":{},"metadata":{}}}]""")))
        assertFalse(safe(assistant(completed = true, finish = "tool-calls")))
        assertFalse(safe(assistant(completed = true, extra = "\"retry\":{\"attempt\":1,\"at\":2}")))
        assertFalse(safe(assistant(content = """[{"type":"text","text":"A"},{"type":"text","text":"B"}]""", completed = true, finish = "stop")))
        assertFalse(safe(assistant()))
    }

    @Test
    fun extractorAllowsReasoningAndFailsClosedOnUnsafeShapes() {
        val reasoningText = """[{"type":"reasoning","text":"hidden"},{"type":"text","text":"Answer"}]"""
        assertEquals(PreviewSnapshot.Text("msg_a", "Answer"), snap(assistant(content = reasoningText), user()))
        assertEquals(
            PreviewSnapshot.Pending("msg_a"),
            snap(assistant(content = """[{"type":"reasoning","text":"hidden"}]"""), user()),
        )
        val invalid = listOf(
            assistant(content = """[{"type":"text","text":"A"},{"type":"tool","id":"t","name":"b","state":{"status":"running","input":{},"metadata":{}}}]"""),
            assistant(content = """[{"type":"image","data":"x"}]"""),
            assistant(content = """[{"type":"text","text":"A"},{"type":"text","text":"B"}]"""),
            assistant(extra = "\"error\":{\"type\":\"provider\",\"message\":\"secret\"}"),
            assistant(extra = "\"retry\":{\"attempt\":1,\"at\":2}"),
            assistant(completed = true, finish = "tool-calls"),
            assistant(completed = true, finish = "content-filter"),
        )
        for (json in invalid) assertEquals(json, PreviewSnapshot.Invalid, snap(json, user()))
        assertEquals(PreviewSnapshot.Invalid, snap(assistant(), assistant(), user()))
        assertEquals(PreviewSnapshot.Invalid, snap(assistant(), user("msg_other"), user()))
        assertEquals(PreviewSnapshot.Invalid, snap(assistant(), """{"id":"msg_c","type":"compaction","status":"running"}""", user()))
        assertEquals(PreviewSnapshot.AnchorMissing, snap(assistant(), user("msg_other")))
        assertEquals(PreviewSnapshot.Invalid, extractPreviewSnapshot(messages(assistant(id = "msg_prompt_1")), "msg_prompt_1"))
        assertEquals(PreviewSnapshot.Invalid, snap(assistant(), user(), user()))
        assertEquals(PreviewSnapshot.Settled, snap(idle(), assistant(completed = true, finish = "stop"), user()))
        assertEquals(
            PreviewSnapshot.FinishedMessage("msg_a", "Done"),
            snap(assistant(content = """[{"type":"text","text":"Done"}]""", completed = true, finish = "stop"), user()),
        )
    }

    @Test
    fun extractorReportsFirstAnchoredAssistantText() {
        var calls = 0
        val page = messages(
            listOf(
                assistant(content = """[{"type":"text","text":"Later"}]"""),
                assistant(content = """[{"type":"reasoning","text":"hidden"}]"""),
                assistant(content = """[{"type":"text","text":"First"}]"""),
                user(),
            ).joinToString(","),
        )
        extractPreviewSnapshot(page, "msg_prompt_1") { calls += 1 }
        assertEquals(1, calls)
    }

    @Test
    fun eligibilityParserRequiresLiveSourceEmptyToolsAndExactSession() {
        fun ok(json: String, session: String = "ses_1") = parseStreamingEligibility(json.toByteArray(), session)
        assertTrue(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"live","tools":[]}}}"""))
        assertFalse(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"live","tools":[]}}}""", "ses_2"))
        assertFalse(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"estimated","tools":[]}}}"""))
        assertFalse(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"live","tools":[{"label":"bash"}]}}}"""))
        assertFalse(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"live"}}}"""))
        assertFalse(ok("""{"data":{"sessionID":"ses_1","prompt":{"source":"live","tools":null}}}"""))
        assertFalse(ok("""{"data":{"sessionID":"""))
        assertFalse(ok("""{"data":{}}"""))
        assertFalse(ok("not json"))
    }
}
