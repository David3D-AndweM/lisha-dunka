package com.lishadunka.streamintegrity

import java.time.Duration
import java.time.Instant

enum class EvidenceKind { START, PROGRESS, END }

data class QualificationPolicy(val version: String, val minPlayedMs: Int, val clockToleranceMs: Int) {
    init {
        require(version.isNotBlank()) { "policy version is required" }
        require(minPlayedMs > 0) { "minPlayedMs must be positive" }
        require(clockToleranceMs >= 0) { "clockToleranceMs must be non-negative" }
    }
}

data class EvidenceRecord(val kind: EvidenceKind, val positionMs: Int, val receivedAt: Instant)

enum class QualificationReason { QUALIFIED, NO_START_EVENT, INSUFFICIENT_PLAYBACK, IMPLAUSIBLE_TIMING }

data class QualificationOutcome(val qualified: Boolean, val reason: QualificationReason)

/**
 * Deterministic qualification of one server-authorized session against a versioned policy (TDS §10.1).
 * Client positions are evidence, not truth: a claimed position is only credited if enough server-observed
 * wall-clock time has elapsed since the session was authorized to make it physically possible.
 * The threshold value itself is a policy input (BP-04), never a constant in code.
 */
object QualificationEvaluator {

    fun evaluate(policy: QualificationPolicy, sessionCreatedAt: Instant, durationMs: Int, evidence: List<EvidenceRecord>): QualificationOutcome {
        if (evidence.none { it.kind == EvidenceKind.START }) return QualificationOutcome(false, QualificationReason.NO_START_EVENT)

        val requiredMs = minOf(policy.minPlayedMs, durationMs)
        val crediting = evidence
            .filter { it.positionMs >= requiredMs }
            .sortedBy { it.receivedAt }
        if (crediting.isEmpty()) return QualificationOutcome(false, QualificationReason.INSUFFICIENT_PLAYBACK)

        val plausible = crediting.any { Duration.between(sessionCreatedAt, it.receivedAt).toMillis() + policy.clockToleranceMs >= requiredMs }
        return if (plausible) {
            QualificationOutcome(true, QualificationReason.QUALIFIED)
        } else {
            QualificationOutcome(false, QualificationReason.IMPLAUSIBLE_TIMING)
        }
    }
}
