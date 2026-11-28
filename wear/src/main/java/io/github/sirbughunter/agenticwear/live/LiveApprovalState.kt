package io.github.sirbughunter.agenticwear.live

/** Render a call-bound event without treating a refresh as a new decision opportunity. */
internal fun LiveVoiceState.withTaskApproval(
    taskPhase: String,
    taskDetail: String,
    incomingApprovalId: String?,
    incomingDetail: String,
    canControl: Boolean,
    resolvedApprovalId: String?,
    incomingScope: String? = null,
): LiveVoiceState {
    val finished = taskPhase in setOf("completed", "failed", "interrupted") ||
        (resolvedApprovalId != null && resolvedApprovalId == approvalId)
    val nextId = if (finished) null else incomingApprovalId ?: approvalId
    return copy(taskPhase = taskPhase, taskDetail = taskDetail.take(400),
        approvalId = nextId,
        approvalScope = if (finished) null else if (incomingApprovalId != null) incomingScope else approvalScope,
        approvalDetail = if (finished) "" else if (incomingApprovalId != null) incomingDetail.take(4000) else approvalDetail,
        canApprove = !finished && (if (incomingApprovalId != null) canControl && phase == "live" && (incomingScope == null || incomingScope == "conversation") else canApprove),
        deciding = deciding && !finished && nextId == approvalId)
}
