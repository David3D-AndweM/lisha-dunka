package com.lishadunka.streamintegrity

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class QualificationEvaluatorTest {

    private val policy = QualificationPolicy("test-policy-v1", minPlayedMs = 30_000, clockToleranceMs = 2_000)
    private val start = Instant.parse("2027-01-01T10:00:00Z")
    private fun at(seconds: Long) = start.plusSeconds(seconds)

    @Test
    fun `session with enough plausible playback qualifies`() {
        val evidence = listOf(EvidenceRecord(EvidenceKind.START, 0, at(1)), EvidenceRecord(EvidenceKind.PROGRESS, 31_000, at(32)))
        assertEquals(QualificationReason.QUALIFIED, QualificationEvaluator.evaluate(policy, start, 180_000, evidence).reason)
    }

    @Test
    fun `missing start event does not qualify`() {
        val evidence = listOf(EvidenceRecord(EvidenceKind.PROGRESS, 31_000, at(32)))
        assertEquals(QualificationReason.NO_START_EVENT, QualificationEvaluator.evaluate(policy, start, 180_000, evidence).reason)
    }

    @Test
    fun `playback below the policy threshold does not qualify`() {
        val evidence = listOf(EvidenceRecord(EvidenceKind.START, 0, at(1)), EvidenceRecord(EvidenceKind.END, 29_999, at(30)))
        assertEquals(QualificationReason.INSUFFICIENT_PLAYBACK, QualificationEvaluator.evaluate(policy, start, 180_000, evidence).reason)
    }

    @Test
    fun `claimed position faster than wall-clock time is implausible`() {
        val evidence = listOf(EvidenceRecord(EvidenceKind.START, 0, at(1)), EvidenceRecord(EvidenceKind.END, 180_000, at(5)))
        val outcome = QualificationEvaluator.evaluate(policy, start, 180_000, evidence)
        assertEquals(false, outcome.qualified)
        assertEquals(QualificationReason.IMPLAUSIBLE_TIMING, outcome.reason)
    }

    @Test
    fun `short recordings qualify when played to the end`() {
        val evidence = listOf(EvidenceRecord(EvidenceKind.START, 0, at(0)), EvidenceRecord(EvidenceKind.END, 20_000, at(21)))
        assertEquals(true, QualificationEvaluator.evaluate(policy, start, 20_000, evidence).qualified)
    }
}
