package dev.eltermino.app

import dev.eltermino.app.agent.AgentApproval
import dev.eltermino.app.agent.AgentApprovals
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class AgentApprovalsTest {
    private fun approval(strong: Boolean = false) = AgentApproval("Claude Code", "web-01", "Eseguire un comando", "reboot", strong = strong)

    @Test
    fun nobodyAnsweringIsANo() = runTest {
        val approvals = AgentApprovals(timeout = 30.seconds)
        val answer = approvals.ask(approval())
        assertFalse(answer.approved)
        assertTrue(answer.timedOut)
    }

    @Test
    fun oneQuestionAtATime() = runTest {
        val approvals = AgentApprovals()
        val first = async { approvals.ask(approval()) }
        val second = async { approvals.ask(AgentApproval("Claude Code", "db-01", "Eliminare", "/tmp/x")) }
        val shown = approvals.pending.filterNotNull().first()
        assertEquals("web-01", shown.where)
        assertEquals(2, approvals.waiting.value)
        approvals.refuse(shown, "  no  ")
        assertEquals("no", first.await().reason)
        val next = approvals.pending.filterNotNull().first()
        assertEquals("db-01", next.where)
        assertTrue(approvals.approve(next))
        assertEquals("click", second.await().approvedBy)
    }

    @Test
    fun aStrongConfirmationNeedsTheFingerprint() = runTest {
        var fingerprint = false
        val approvals = AgentApprovals(authenticate = { fingerprint }, strongAvailable = { true })
        val answer = async { approvals.ask(approval(strong = true)) }
        val shown = approvals.pending.filterNotNull().first()
        assertFalse(approvals.approve(shown))
        fingerprint = true
        assertTrue(approvals.approve(shown))
        assertEquals("touchid", answer.await().approvedBy)
    }
}
