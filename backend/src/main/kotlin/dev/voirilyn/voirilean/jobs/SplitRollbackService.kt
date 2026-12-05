package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.dataDir
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.logger.VoirileanLogger
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.source.WorkspaceManager
import dev.voirilyn.voirilean.utils.HttpStatus
import kotlinx.datetime.Clock
import java.io.File

class SplitRollbackService(
    private val projects: Projects,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val diagnostics: Diagnostics,
    private val acceptances: Acceptances,
    private val sourceStore: SourceStore,
    private val workspaceManager: WorkspaceManager,
    private val snapshotService: PanelSnapshotService,
) {
    private val logger = VoirileanLogger.getLogger<SplitRollbackService>()

    suspend fun handleGiveUpAndMaybeRollback(
        session: SessionRecord,
        user: AuthUser,
        req: GiveUpRequest,
        workerRegistry: WorkerRegistry,
        bypassEvidenceMinLength: Boolean = false,
    ): GiveUpResponse {
        val reasonText = (req.reason ?: "").trim().ifBlank { "Abandoned by user" }
        val evidenceText = (req.evidence ?: req.reason ?: "").trim()

        if (req.reasonType == GiveUpReason.INVALID_STATEMENT && !bypassEvidenceMinLength) {
            if (evidenceText.length < 20) {
                finishCall(
                    HttpStatus.BadRequest.subStatus("INVALID_STATEMENT 放弃必须提供至少 20 个字符的反例、类型矛盾或不可证依据 (evidence)")
                )
            }
        }

        var cancelledJobs = 0
        var workspaceDeleted = false
        var rollbackTriggered = false
        var rolledBackSplitId: SplitId? = null
        var revertedCardIds = emptyList<String>()
        var needsHumanReview = false
        lateinit var updatedSession: SessionRecord

        sourceStore.integrationLock(session.projectId).withLock {
            val freshSession = sessions.findById(session.id)
            if (freshSession == null || !freshSession.state.isActive()) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("会话已结束 (${freshSession?.state})，无法执行 giveup"))
            }

            // Cancel in-flight jobs & delete workspace under integrationLock so worker callbacks cannot race
            for (d in diagnostics.listActiveBySession(session.id)) {
                d.workerNodeId?.let { workerRegistry.sendCancel(it, d.id.value, reasonText) }
                diagnostics.markFinished(d.id, DiagnosticState.CANCELLED, null, reasonText, d.buildSeedUsed, null, d.logExcerpt)
                cleanupPendingSplitForDiagnostic(d, reasonText)
                cancelledJobs++
            }
            for (a in acceptances.listActiveBySession(session.id)) {
                a.workerNodeId?.let { workerRegistry.sendCancel(it, a.id.value, reasonText) }
                acceptances.markFinished(a.id, AcceptanceState.CANCELLED, null, reasonText)
                cancelledJobs++
            }
            workspaceDeleted = workspaceManager.deleteWorkspace(session.id)

            updatedSession = sessions.updateState(
                id = session.id,
                state = SessionState.GIVEN_UP,
                failureReason = reasonText,
                giveUpReason = req.reasonType,
                giveUpDetail = req.reason,
                giveUpEvidence = req.evidence,
                clearWorkspace = true,
                finished = true,
            )!!

            val project = projects.findById(session.projectId)!!
            val card = cards.findById(session.cardId)!!
            if (card.status == CardStatus.ACTIVE) {
                cards.updateStatus(card.id, CardStatus.READY)
            }

            if (req.reasonType != GiveUpReason.OTHER || !req.reason.isNullOrBlank()) {
                val fbKind = if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                    FeedbackKind.INVALID_STATEMENT
                } else {
                    FeedbackKind.GIVE_UP
                }
                val msg = buildString {
                    append(reasonText)
                    if (evidenceText.isNotBlank() && evidenceText != reasonText) {
                        append("\nEvidence: ").append(evidenceText)
                    }
                }
                cardFeedbacks.create(
                    projectId = project.id,
                    cardId = card.id,
                    fromSessionId = session.id,
                    byUserId = user.id,
                    splitId = card.createdBySplitId,
                    kind = fbKind,
                    reason = req.reasonType.name,
                    message = msg,
                )
            }

            if (req.reasonType == GiveUpReason.INVALID_STATEMENT) {
                val unresolved = cardFeedbacks.listUnresolvedInvalidForCard(card.id)
                val streak = if (project.config.deduplicateInvalidBySameUser) {
                    unresolved.mapNotNull { it.byUserId }.distinct().size
                } else {
                    unresolved.size
                }
                cards.updateInvalidStreak(card.id, streak)

                if (streak >= project.config.invalidStatementThreshold) {
                    if (card.kind == CardKind.TERMINAL && !project.config.autoRollbackGenesis) {
                        cards.updateStatus(card.id, CardStatus.NEEDS_HUMAN_REVIEW)
                        cardFeedbacks.create(
                            projectId = project.id,
                            cardId = card.id,
                            fromSessionId = session.id,
                            byUserId = user.id,
                            splitId = null,
                            kind = FeedbackKind.ROLLBACK_NOTICE,
                            reason = "TERMINAL_INVALID_THRESHOLD",
                            message = "TERMINAL 卡片累计 $streak 次 INVALID_STATEMENT 报告，已转入 NEEDS_HUMAN_REVIEW 等待人工决定。",
                        )
                        needsHumanReview = true
                    } else if (card.kind == CardKind.TERMINAL && project.config.autoRollbackGenesis) {
                        rollbackTerminalToGenesis(project, card, "Auto rollback from TERMINAL invalidation ($streak reports)", workerRegistry)
                        rollbackTriggered = true
                        revertedCardIds = listOf(card.code)
                    } else if (card.createdBySplitId != null) {
                        val split = cardSplits.findById(card.createdBySplitId)
                        if (split != null && split.status == SplitStatus.APPLIED) {
                            val res = executeRollbackUnderLock(
                                project = project,
                                rootSplit = split,
                                triggerCard = card,
                                reason = "Child ${card.code} reached $streak INVALID_STATEMENT reports",
                                workerRegistry = workerRegistry,
                            )
                            rollbackTriggered = true
                            rolledBackSplitId = split.id
                            revertedCardIds = res
                        }
                    } else {
                        // Top-level manually added card without parent split
                        cards.updateStatus(card.id, CardStatus.NEEDS_HUMAN_REVIEW)
                        needsHumanReview = true
                    }
                }
            }
        }

        snapshotService.notifyChanged(session.projectId)
        return GiveUpResponse(
            sessionId = session.id,
            projectId = session.projectId,
            cardId = session.cardId,
            state = updatedSession.state,
            reasonType = req.reasonType,
            workspaceDeleted = workspaceDeleted,
            cancelledJobs = cancelledJobs,
            rollbackTriggered = rollbackTriggered,
            rolledBackSplitId = rolledBackSplitId,
            revertedCardIds = revertedCardIds,
            needsHumanReview = needsHumanReview,
            finishedAt = updatedSession.finishedAt ?: Clock.System.now(),
        )
    }

    suspend fun rollbackTerminalToGenesis(
        project: ProjectRecord,
        terminalCard: CardRecord,
        reason: String,
        workerRegistry: WorkerRegistry,
    ) {
        val childSplits = cardSplits.listByProject(project.id)
            .filter { it.status == SplitStatus.APPLIED && it.parentCardId == terminalCard.id }
        for (sp in childSplits) {
            executeRollbackUnderLock(project, sp, null, "TERMINAL rolled back: $reason", workerRegistry, allowActiveParent = true)
        }
        val activeSess = sessions.findActiveByCard(terminalCard.id)
        if (activeSess != null) {
            cancelAndCloseSession(activeSess, reason, workerRegistry)
        }
        cards.markRolledBack(terminalCard.id)
        cardFeedbacks.markResolvedForCard(terminalCard.id)
        projects.updateProject(project.id, status = ProjectStatus.ACTIVE, clearTerminalCard = true)
        project.genesisCardId?.let { genesisId ->
            cards.updateStatus(genesisId, CardStatus.READY)
            cardFeedbacks.create(
                projectId = project.id,
                cardId = genesisId,
                fromSessionId = null,
                byUserId = null,
                splitId = null,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "TERMINAL_ROLLED_BACK",
                message = "终极卡 ${terminalCard.code} 已被撤销并退回 GENESIS: $reason",
            )
        }
        logger.info("Rolled back TERMINAL card ${terminalCard.code} in project ${project.id} to GENESIS")
    }

    suspend fun adminRollbackSplit(
        projectId: ProjectId,
        splitId: SplitId,
        reason: String,
        workerRegistry: WorkerRegistry,
    ): List<String> = sourceStore.integrationLock(projectId).withLock {
        val project = projects.findById(projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val split = cardSplits.findById(splitId) ?: finishCall(HttpStatus.NotFound.subStatus("Split 记录不存在"))
        if (split.projectId != projectId) finishCall(HttpStatus.BadRequest)
        if (split.status != SplitStatus.APPLIED) {
            finishCall(HttpStatus.InvalidSessionState.subStatus("Split 状态为 ${split.status}，无法回退"))
        }
        val res = executeRollbackUnderLock(project, split, null, reason, workerRegistry)
        snapshotService.notifyChanged(projectId)
        res
    }

    private suspend fun cleanupPendingSplitForDiagnostic(d: DiagnosticRecord, reason: String) {
        if (d.kind != DiagnosticKind.SPLIT_TYPECHECK) return
        val spId = d.splitId
        if (spId != null) {
            runCatching { cardSplits.markFailed(spId, reason) }
            File(dataDir, "projects/${d.projectId.value}/pending-splits/${spId.value}.json").delete()
        } else {
            File(dataDir, "projects/${d.projectId.value}/pending-splits/terminal-${d.id.value}.json").delete()
        }
    }

    private suspend fun cancelAndCloseSession(sess: SessionRecord, reason: String, workerRegistry: WorkerRegistry) {
        for (d in diagnostics.listActiveBySession(sess.id)) {
            d.workerNodeId?.let { workerRegistry.sendCancel(it, d.id.value, reason) }
            diagnostics.markFinished(d.id, DiagnosticState.CANCELLED, null, reason, d.buildSeedUsed, null, d.logExcerpt)
            cleanupPendingSplitForDiagnostic(d, reason)
        }
        for (a in acceptances.listActiveBySession(sess.id)) {
            a.workerNodeId?.let { workerRegistry.sendCancel(it, a.id.value, reason) }
            acceptances.markFinished(a.id, AcceptanceState.CANCELLED, null, reason)
        }
        workspaceManager.deleteWorkspace(sess.id)
        sessions.updateState(
            id = sess.id,
            state = SessionState.ROLLED_BACK,
            failureReason = reason,
            clearWorkspace = true,
            finished = true,
        )
    }

    private suspend fun executeRollbackUnderLock(
        project: ProjectRecord,
        rootSplit: CardSplitRecord,
        triggerCard: CardRecord?,
        reason: String,
        workerRegistry: WorkerRegistry,
        allowActiveParent: Boolean = false,
    ): List<String> {
        val parentBefore = cards.findById(rootSplit.parentCardId)
        if (parentBefore != null && !allowActiveParent) {
            if (parentBefore.status.isTerminalComplete()) {
                finishCall(HttpStatus.Conflict.subStatus("父卡 ${parentBefore.code} 已完成集成，无法回退该拆卡"))
            }
            if (sessions.findActiveByCard(parentBefore.id) != null) {
                finishCall(HttpStatus.Conflict.subStatus("父卡 ${parentBefore.code} 当前存在活跃会话，请先关闭后再回退"))
            }
        }
        val allProjectSplits = cardSplits.listByProject(project.id)
            .filter { it.status == SplitStatus.APPLIED }
        val allProjectCards = cards.listByProject(project.id).associateBy { it.id.value }

        // Collect all descendant splits & child cards rooted at rootSplit
        val splitsToRollback = linkedMapOf<SplitId, CardSplitRecord>()
        val queue = ArrayDeque<CardSplitRecord>()
        queue.addLast(rootSplit)
        splitsToRollback[rootSplit.id] = rootSplit

        val allAffectedCardIds = linkedSetOf<String>()
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            for (cid in cur.childCardIds) {
                allAffectedCardIds.add(cid)
                for (sub in allProjectSplits) {
                    if (sub.parentCardId.value == cid && sub.id !in splitsToRollback) {
                        splitsToRollback[sub.id] = sub
                        queue.addLast(sub)
                    }
                }
            }
        }

        // Preserve already COMPLETED sibling/descendant cards in mainline so mainline remains 100% buildable!
        val preservedCompleted = mutableListOf<String>()
        val revertedCodes = mutableListOf<String>()
        val evidenceSummary = StringBuilder()

        for (cid in allAffectedCardIds) {
            val c = allProjectCards[cid] ?: continue
            if (c.status.isTerminalComplete()) {
                preservedCompleted.add(c.code)
                continue
            }
            if (!c.status.isVoided()) {
                val activeSess = sessions.findActiveByCard(c.id)
                if (activeSess != null) {
                    cancelAndCloseSession(activeSess, "Split rolled back: $reason", workerRegistry)
                }
                cards.markRolledBack(c.id)
                revertedCodes.add(c.code)
                val fbs = cardFeedbacks.listUnresolvedInvalidForCard(c.id)
                for (fb in fbs) {
                    evidenceSummary.append("- [${c.code}] ${fb.message.take(240)}\n")
                }
                cardFeedbacks.markResolvedForCard(c.id)
            }
        }

        for (sp in splitsToRollback.values) {
            cardSplits.markRolledBack(sp.id, reason)
        }

        // Restore root parent card dependencies & status
        val parentCard = cards.findById(rootSplit.parentCardId)
        if (parentCard != null) {
            val activeCardsNow = cards.listByProject(project.id).filter { !it.status.isVoided() }.associateBy { it.code }
            val restoredDeps = rootSplit.parentPrevDependsOn
                .map { CardId(it).cardCode() }
                .filter { it in activeCardsNow }
            val depsDone = restoredDeps.all { activeCardsNow[it]?.status?.isTerminalComplete() == true }
            val restoredStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
            cards.updateAfterSplit(parentCard.id, restoredDeps, restoredStatus)

            val notice = buildString {
                appendLine("拆卡 ${rootSplit.id} 已自动回退: $reason")
                if (triggerCard != null) appendLine("触发子卡: ${triggerCard.code}")
                if (revertedCodes.isNotEmpty()) appendLine("已作废未完成子卡: ${revertedCodes.joinToString(", ")}")
                if (preservedCompleted.isNotEmpty()) {
                    appendLine("已保留已完成并集成的兄弟子卡: ${preservedCompleted.joinToString(", ")} (主线代码仍可正常引用)")
                }
                if (evidenceSummary.isNotEmpty()) {
                    appendLine("汇总的无效声明/反馈依据:")
                    append(evidenceSummary.toString())
                }
            }
            cardFeedbacks.create(
                projectId = project.id,
                cardId = parentCard.id,
                fromSessionId = null,
                byUserId = triggerCard?.createdBy,
                splitId = rootSplit.id,
                kind = FeedbackKind.ROLLBACK_NOTICE,
                reason = "SPLIT_ROLLED_BACK",
                message = notice.trim(),
            )
        }

        cards.refreshBlockedToReady(project.id)
        logger.info("Rolled back split ${rootSplit.id} on ${rootSplit.parentCardId}: reverted=$revertedCodes preserved=$preservedCompleted")
        return revertedCodes
    }
}
