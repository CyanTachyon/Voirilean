package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.HttpStatus

/**
 * Unified domain service for card queries, claimability evaluation, creation, editing (with full DAG
 * cycle validation), reopen/rollback, archiving, and TERMINAL approval.
 */
class CardService(
    private val projects: Projects,
    private val projectAdmins: ProjectAdmins,
    private val cards: Cards,
    private val cardSplits: CardSplits,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val jobs: Jobs,
    private val users: Users,
    private val sourceStore: SourceStore,
    private val projectService: ProjectService,
    private val sessionLifecycle: SessionLifecycleService,
    private val cardSplitService: CardSplitService,
    private val snapshotService: PanelSnapshotService,
) {
    fun validateTargetCode(code: String, targetCode: String) {
        val targetPath = "src/Targets/$code.lean"
        val scan = SourceChecks.scanTexts(mapOf(targetPath to targetCode), jobConfig.forbiddenTokens)
        if (!scan.passed) {
            val v = scan.violations.first()
            finishCall(HttpStatus.BadRequest.subStatus("targetCode 包含禁用符号 '${v.token}' (line ${v.line})"))
        }
    }

    suspend fun resolveCardWithProject(rawId: String, projectIdParam: String?): Pair<CardRecord, ProjectRecord> {
        return if (rawId.contains(':')) {
            val card = cards.findById(CardId(rawId)) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (!projectIdParam.isNullOrBlank() && card.projectId.value != projectIdParam.trim()) {
                finishCall(HttpStatus.BadRequest.subStatus("卡片所属项目 (${card.projectId.value}) 与 projectId 参数不一致"))
            }
            val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            card to project
        } else {
            val project = projectService.resolveProjectOrFail(projectIdParam)
            val card = cards.findByProjectAndCode(project.id, rawId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            card to project
        }
    }

    fun evaluateClaimability(
        project: ProjectRecord,
        card: CardRecord,
        allByCode: Map<String, CardRecord>,
        allById: Map<CardId, CardRecord>,
        activeSessions: List<SessionRecord>,
        activeUsers: Map<UserId, UserRecord>,
    ): Pair<Boolean, String?> {
        val res = CardGraphValidator.checkClaimable(project, card, allByCode, allById, activeSessions, activeUsers)
        return res.claimable to res.reason
    }

    suspend fun buildCardDetail(
        project: ProjectRecord,
        card: CardRecord,
        allCards: List<CardRecord>? = null,
        activeSessions: List<SessionRecord>? = null,
    ): CardDetail {
        val projectCards = allCards ?: cards.listByProject(project.id)
        val allByCode = projectCards.associateBy { it.code }
        val allById = projectCards.associateBy { it.id }
        val liveSessions = activeSessions ?: sessions.listActiveByProject(project.id)
        val rawFeedbacks = cardFeedbacks.listByCard(card.id)
        val userMap = users.findByIds((liveSessions.map { it.userId } + rawFeedbacks.mapNotNull { it.byUserId }).distinct())
        val act = liveSessions.firstOrNull { it.cardId == card.id }

        val depsView = card.dependsOn.map { dep ->
            val code = CardId(dep).cardCode()
            val dc = allByCode[code]
            CardDependencyView(dc?.id ?: CardId.of(project.id, code), code, dc?.title ?: code, dc?.status ?: CardStatus.BLOCKED)
        }
        val (claimable, reason) = evaluateClaimability(project, card, allByCode, allById, liveSessions, userMap)

        val feedbacks = rawFeedbacks.map { it.toView(userMap) }
        val unresolvedInvalid = rawFeedbacks.filter { it.kind == FeedbackKind.INVALID_STATEMENT && !it.resolvedByRollback }
        val invalidStreak = if (project.config.deduplicateInvalidBySameUser) {
            unresolvedInvalid.mapNotNull { it.byUserId }.distinct().size
        } else {
            unresolvedInvalid.size
        }

        return CardDetail(
            id = card.id,
            projectId = card.projectId,
            code = card.code,
            title = card.title,
            kind = card.kind,
            status = card.status,
            priority = card.priority,
            description = card.description,
            dependsOn = depsView,
            ownedPaths = card.ownedPaths,
            notesPaths = card.notesPaths,
            targetPath = card.targetPath,
            targetCode = card.targetCode,
            splitDepth = card.splitDepth,
            createdBySplitId = card.createdBySplitId,
            invalidStatementStreak = invalidStreak,
            claimable = claimable,
            unclaimableReason = reason,
            activeSession = act?.let { s ->
                ActiveSessionBrief(s.id, s.userId, userMap[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
            },
            feedbacks = feedbacks,
            reviewSummary = card.reviewSummary,
            updatedAt = card.updatedAt,
        )
    }

    suspend fun listCardsForWork(
        projectIdParam: String?,
        statuses: Set<CardStatus>?,
        kind: CardKind?,
        group: String?,
        readyOnly: Boolean,
        search: String?,
        begin: Long,
        count: Int,
    ): Slice<CardSummary> {
        val project = projectService.resolveProjectOrFail(projectIdParam)
        val projectCardsList = cards.listByProject(project.id)
        val allByCode = projectCardsList.associateBy { it.code }
        val allById = projectCardsList.associateBy { it.id }
        val activeSessions = sessions.listActiveByProject(project.id)
        val userMap = users.findByIds(activeSessions.map { it.userId }.distinct())
        val activeByCard = activeSessions.associateBy { it.cardId }
        val invalidStreaks = cardFeedbacks.countUnresolvedInvalidByProject(project.id, project.config.deduplicateInvalidBySameUser)

        fun toSummary(card: CardRecord, claimable: Boolean): CardSummary {
            val act = activeByCard[card.id]
            return CardSummary(
                id = card.id,
                projectId = card.projectId,
                code = card.code,
                title = card.title,
                kind = card.kind,
                status = card.status,
                priority = card.priority,
                dependsOn = card.dependsOn,
                ownedPaths = card.ownedPaths,
                targetPath = card.targetPath,
                splitDepth = card.splitDepth,
                invalidStatementStreak = invalidStreaks[card.id] ?: 0,
                claimable = claimable,
                activeSession = act?.let { s ->
                    ActiveSessionBrief(s.id, s.userId, userMap[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                },
                updatedAt = card.updatedAt,
            )
        }

        val filtered = projectCardsList
            .filter { card ->
                val statusOk = if (!statuses.isNullOrEmpty()) {
                    card.status in statuses
                } else {
                    !card.status.isVoided()
                }
                statusOk &&
                    (kind == null || card.kind == kind) &&
                    (group == null || card.derivedGroup.equals(group, ignoreCase = true)) &&
                    (search.isNullOrBlank() || card.code.contains(search, true) || card.title.contains(search, true))
            }
            .map { card -> card to evaluateClaimability(project, card, allByCode, allById, activeSessions, userMap).first }
            .filter { (_, claimable) -> !readyOnly || claimable }
            .sortedWith(compareByDescending<Pair<CardRecord, Boolean>> { it.first.priority }.thenBy { it.first.code })

        val pageList = filtered.drop(begin.toInt()).take(count)
        return Slice(filtered.size.toLong(), begin, pageList.map { (card, claimable) -> toSummary(card, claimable) })
    }

    suspend fun getCardDetail(rawId: String, projectIdParam: String?): CardDetail {
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        return buildCardDetail(project, card)
    }

    suspend fun getPanelCardDetail(
        rawId: String,
        projectIdParam: String?,
        includePrivateUserInfo: Boolean,
    ): PanelCardDetailResponse {
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        data class DetailReadSet(
            val freshCard: CardRecord,
            val freshProject: ProjectRecord,
            val allCards: List<CardRecord>,
            val cardSessions: List<SessionRecord>,
            val jobRollups: Map<SessionId, Jobs.SessionJobRollup>,
            val rawFeedbacks: List<CardFeedbackRecord>,
            val splitRecord: CardSplitRecord?,
            val userMap: Map<UserId, UserRecord>,
        )
        val data = SqlDatabase.txRepeatableReadOnly {
            val freshCard = cards.findById(card.id) ?: card
            val freshProject = projects.findById(project.id) ?: project
            val allCards = cards.listByProject(project.id)
            val cardSessions = sessions.listByCard(freshCard.id, limit = 100)
            val jobRollups = jobs.summarizeBySessions(cardSessions.map { it.id })
            val rawFeedbacks = cardFeedbacks.listByCard(freshCard.id, limit = 100)
            val splitRecord = freshCard.createdBySplitId?.let { cardSplits.findById(it) }
            val userIds = (
                cardSessions.map { it.userId } +
                    rawFeedbacks.mapNotNull { it.byUserId } +
                    listOfNotNull(freshCard.completedByUserId)
                ).distinct()
            val userMap = users.findByIds(userIds)
            DetailReadSet(freshCard, freshProject, allCards, cardSessions, jobRollups, rawFeedbacks, splitRecord, userMap)
        }
        val freshCard = data.freshCard
        val freshProject = data.freshProject
        val allByCode = data.allCards.associateBy { it.code }
        val allById = data.allCards.associateBy { it.id }

        fun CardRecord.toRef(): PanelCardRef = PanelCardRef(
            code = code,
            title = title,
            kind = kind,
            status = status.name.lowercase(),
        )

        val parentCard = data.splitRecord?.let { allById[it.parentCardId] }?.toRef()
        val siblings = if (freshCard.createdBySplitId != null) {
            data.allCards
                .filter { it.createdBySplitId == freshCard.createdBySplitId && it.id != freshCard.id }
                .map { it.toRef() }
        } else emptyList()
        val dependsOn = freshCard.dependsOn.mapNotNull { dep -> allByCode[CardId(dep).cardCode()]?.toRef() }
        val dependents = data.allCards
            .filter { other -> other.id != freshCard.id && other.dependsOn.any { CardId(it).cardCode() == freshCard.code } }
            .map { it.toRef() }

        val activeSessions = data.cardSessions.count { it.state.isActive() }
        val completedSessions = data.cardSessions.count { it.state == SessionState.COMPLETED }
        val givenUpSessions = data.cardSessions.count { it.state == SessionState.GIVEN_UP }
        val timedOutSessions = data.cardSessions.count { it.state == SessionState.TIMED_OUT }
        val rolledBackSessions = data.cardSessions.count { it.state == SessionState.ROLLED_BACK }

        val invalidStatementTotal = data.rawFeedbacks.count { it.kind == FeedbackKind.INVALID_STATEMENT }
        val unresolvedInvalid = data.rawFeedbacks.filter { it.kind == FeedbackKind.INVALID_STATEMENT && !it.resolvedByRollback }
        val invalidStatementUnresolved = if (freshProject.config.deduplicateInvalidBySameUser) {
            unresolvedInvalid.mapNotNull { it.byUserId }.distinct().size
        } else {
            unresolvedInvalid.size
        }
        val tooHardCount = data.rawFeedbacks.count {
            it.kind == FeedbackKind.GIVE_UP && it.reason.equals("TOO_HARD", ignoreCase = true)
        }
        val explicitOtherCount = data.rawFeedbacks.count {
            it.kind == FeedbackKind.GIVE_UP && !it.reason.equals("TOO_HARD", ignoreCase = true)
        }
        val otherGiveUpCount = maxOf(explicitOtherCount, (givenUpSessions - invalidStatementTotal - tooHardCount).coerceAtLeast(0))

        val sessionItems = data.cardSessions.map { s ->
            val u = data.userMap[s.userId]
            val rollup = data.jobRollups[s.id]
            PanelCardSessionItem(
                id = s.id.value,
                state = s.state.name.lowercase(),
                username = u?.username,
                displayName = u?.displayName,
                email = if (includePrivateUserInfo) u?.email else null,
                failureReason = s.failureReason,
                jobCount = rollup?.count ?: 0,
                lastJobKind = rollup?.lastKind?.name,
                lastJobState = rollup?.lastState?.name?.lowercase(),
                createdAt = s.createdAt.toString(),
                expiresAt = s.expiresAt.toString(),
            )
        }

        val completedByUser = freshCard.completedByUserId?.let { data.userMap[it] }
        return PanelCardDetailResponse(
            id = freshCard.id.value,
            projectId = freshCard.projectId.value,
            code = freshCard.code,
            title = freshCard.title,
            kind = freshCard.kind,
            status = freshCard.status.name.lowercase(),
            priority = freshCard.priority,
            splitDepth = freshCard.splitDepth,
            description = freshCard.description,
            ownedPaths = freshCard.ownedPaths,
            notesPaths = freshCard.notesPaths,
            targetPath = freshCard.targetPath,
            createdBySplitId = freshCard.createdBySplitId?.value,
            parentCard = parentCard,
            siblings = siblings,
            dependsOn = dependsOn,
            dependents = dependents,
            completedByUsername = completedByUser?.username,
            completedByDisplayName = completedByUser?.displayName,
            completedAt = freshCard.completedAt?.toString(),
            completionDurationMs = freshCard.completionDurationMs,
            reviewSummary = freshCard.reviewSummary,
            updatedAt = freshCard.updatedAt.toString(),
            giveUpStats = CardGiveUpStats(
                totalSessions = data.cardSessions.size,
                activeSessions = activeSessions,
                completedSessions = completedSessions,
                givenUpSessions = givenUpSessions,
                timedOutSessions = timedOutSessions,
                rolledBackSessions = rolledBackSessions,
                invalidStatementTotal = invalidStatementTotal,
                invalidStatementUnresolved = invalidStatementUnresolved,
                invalidStatementThreshold = freshProject.config.invalidStatementThreshold,
                deduplicateInvalidBySameUser = freshProject.config.deduplicateInvalidBySameUser,
                tooHardCount = tooHardCount,
                otherGiveUpCount = otherGiveUpCount,
            ),
            sessions = sessionItems,
            feedbacks = data.rawFeedbacks.map { it.toView(data.userMap) },
        )
    }

    suspend fun adminMarkCardStatus(
        admin: AuthUser,
        rawId: String,
        projectIdParam: String?,
        req: AdminMarkCardStatusRequest,
    ): AdminMarkCardStatusResponse {
        if (req.status != CardStatus.ERROR && req.status != CardStatus.CANCELED) {
            finishCall(HttpStatus.BadRequest.subStatus("仅支持将卡片标记为 ERROR 或 CANCELED"))
        }
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        projectAdmins.requireProjectAdmin(admin, project.id)
        val reasonText = req.reason?.trim()?.takeIf { it.isNotEmpty() }?.take(1000)
            ?: "管理员 ${admin.username} 手动标记为 ${req.status.name}"
        val cancelEffects = mutableListOf<CancelJobEffect>()

        val affected = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(project.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
            val fresh = cards.findById(card.id)
                ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (fresh.kind == CardKind.GENESIS) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS 初始元卡片不可标记为 ${req.status}"))
            }
            if (fresh.kind == CardKind.TERMINAL) {
                finishCall(HttpStatus.BadRequest.subStatus("TERMINAL 终极卡请使用「退回 GENESIS」或审批驳回操作"))
            }
            if (fresh.status.isTerminalComplete()) {
                finishCall(HttpStatus.Conflict.subStatus("已完成 (COMPLETED) 的卡片不可标记为 ${req.status}"))
            }
            if (fresh.status.isVoided()) {
                finishCall(HttpStatus.Conflict.subStatus("卡片已处于终结状态 (${fresh.status})，无法重复标记"))
            }

            val codes = if (req.status == CardStatus.ERROR) {
                val split = fresh.createdBySplitId
                    ?.let { cardSplits.findById(it) }
                    ?.takeIf { it.status == SplitStatus.APPLIED }
                if (split != null) {
                    val cascaded = cardSplitService.executeRollbackInTx(
                        project = lockedProject,
                        rootSplit = split,
                        triggerCard = fresh,
                        reason = reasonText,
                        cancelEffects = cancelEffects,
                    )
                    cardFeedbacks.create(fresh.id, admin.id, FeedbackKind.HUMAN_NOTE, "ADMIN_MARK_ERROR", reasonText)
                    cascaded
                } else {
                    sessions.findActiveByCard(fresh.id)?.let {
                        cardSplitService.cancelAndCloseSessionInTx(it, "Admin marked ERROR: $reasonText", cancelEffects)
                    }
                    cards.updateStatus(fresh.id, CardStatus.ERROR, clearCompletion = true)
                    cardFeedbacks.markResolvedForCard(fresh.id)
                    cardFeedbacks.create(fresh.id, admin.id, FeedbackKind.HUMAN_NOTE, "ADMIN_MARK_ERROR", reasonText)
                    val propagated = cardSplitService.propagateDeadOutgoingEdgesInTx(lockedProject, reasonText, cancelEffects)
                    cards.refreshBlockedToReady(lockedProject.id)
                    (listOf(fresh.code) + propagated).distinct()
                }
            } else {
                sessions.findActiveByCard(fresh.id)?.let {
                    cardSplitService.cancelAndCloseSessionInTx(it, "Admin marked CANCELED: $reasonText", cancelEffects)
                }
                cards.updateStatus(fresh.id, CardStatus.CANCELED, clearCompletion = true)
                cardFeedbacks.markResolvedForCard(fresh.id)
                cardFeedbacks.create(fresh.id, admin.id, FeedbackKind.HUMAN_NOTE, "ADMIN_MARK_CANCELED", reasonText)
                val propagated = cardSplitService.propagateDeadOutgoingEdgesInTx(lockedProject, reasonText, cancelEffects)
                cards.refreshBlockedToReady(lockedProject.id)
                (listOf(fresh.code) + propagated).distinct()
            }
            projects.bumpStateVersion(lockedProject.id)
            codes
        }

        cardSplitService.dispatchCancelEffects(cancelEffects)
        snapshotService.notifyChanged(project.id)
        if (cancelEffects.isNotEmpty()) {
            snapshotService.notifyJobsChanged()
        }
        return AdminMarkCardStatusResponse(
            id = card.id.value,
            code = card.code,
            status = req.status,
            affectedCardCodes = affected,
        )
    }

    private data class CreatedCardResult(
        val card: CardRecord,
        val project: ProjectRecord,
        val allCards: List<CardRecord>,
    )

    private suspend fun createCardInternal(actor: AuthUser, req: AdminCreateCardRequest, isAdmin: Boolean): CreatedCardResult {
        if (!isAdmin && !actor.permission.isAdmin() && !actor.canCreateCard && !projectAdmins.isProjectAdmin(req.projectId, actor.id)) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获授权创建任务卡 (canCreateCard=false)"))
        }
        if (!CARD_CODE_REGEX.matches(req.code)) {
            finishCall(HttpStatus.BadRequest.subStatus("无效卡片代号: ${req.code}"))
        }
        if (!isAdmin) {
            if (req.code == "GENESIS" || req.code == "TERMINAL") {
                finishCall(HttpStatus.BadRequest.subStatus("无效或保留卡片代号: ${req.code}"))
            }
            if (req.kind == CardKind.GENESIS || req.kind == CardKind.TERMINAL || req.kind == CardKind.SPEC || req.kind == CardKind.MAINTENANCE) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS / TERMINAL / SPEC / MAINTENANCE 卡片不允许通过此接口创建，请使用 split、submit_terminal 或管理员建卡"))
            }
            if (req.targetCode.isNullOrBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("自主建卡必须提供非空 Lean targetCode"))
            }
        }

        val cleanOwned = runCatching {
            if (isAdmin) CardGraphValidator.validateOwnedPaths(req.ownedPaths, req.code, req.kind)
            else CardGraphValidator.validateOwnedImplPaths(req.ownedPaths, req.code)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

        val normalizedTargetCode = req.targetCode?.takeIf { it.isNotBlank() }
        if (normalizedTargetCode != null) {
            validateTargetCode(req.code, normalizedTargetCode)
        }

        val result = SqlDatabase.tx {
            val project = projects.lockForUpdate(req.projectId)
                ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在: ${req.projectId}"))
            if (cards.findByProjectAndCode(project.id, req.code) != null) {
                finishCall(HttpStatus.Conflict.subStatus("项目 ${project.slug} 中卡片代号 '${req.code}' 已存在"))
            }
            val allCardsList = cards.listByProject(project.id)
            if (req.kind == CardKind.SPEC) {
                val mainlineFiles = sourceStore.currentManifest(project.id).keys
                val specOwned = cleanOwned.filter { it.startsWith("src/Specs/") }
                val existingSpecs = allCardsList.filter { !it.status.isVoided() }.flatMap { it.ownedPaths.filter { p -> p.startsWith("src/Specs/") } }
                CardGraphValidator.findSpecPathConflict(specOwned, mainlineFiles, existingSpecs)?.let { err ->
                    finishCall(HttpStatus.Conflict.subStatus(err))
                }
            }

            val allByCode = allCardsList.associateBy { it.code }
            if (req.kind == CardKind.MAINTENANCE) {
                for (tc in CardGraphValidator.ownedTargetCodes(cleanOwned)) {
                    val targetCard = allByCode[tc]
                        ?: finishCall(HttpStatus.BadRequest.subStatus("待修复目标卡片 '$tc' 不存在"))
                    if (targetCard.status.isVoided()) {
                        finishCall(HttpStatus.BadRequest.subStatus("待修复目标卡片 '$tc' 已作废 (${targetCard.status})"))
                    }
                    if (!targetCard.hasTargetCode) {
                        finishCall(HttpStatus.BadRequest.subStatus("目标卡片 '$tc' 没有锁定 targetCode，无法编辑 src/Targets/$tc.lean"))
                    }
                }
            }
            val normDeps = req.dependsOn.map { CardId(it.trim()).cardCode() }.distinct()
            val unknownDeps = normDeps.filter { it !in allByCode || allByCode[it]!!.status.isVoided() }
            if (unknownDeps.isNotEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未知或已作废前置依赖: ${unknownDeps.joinToString(", ")}"))
            }
            val depsDone = normDeps.all { allByCode[it]?.status?.isDependencySatisfied() == true }
            val initialStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
            val created = cards.insertCard(
                projectId = project.id,
                code = req.code,
                title = req.title,
                kind = req.kind,
                status = initialStatus,
                priority = req.priority,
                description = req.description,
                dependsOn = normDeps,
                ownedPaths = cleanOwned,
                targetCode = normalizedTargetCode,
            )
            projects.bumpStateVersion(project.id)
            CreatedCardResult(created, project, allCardsList + created)
        }
        snapshotService.notifyChanged(result.project.id)
        return result
    }

    suspend fun createCardSummaryForWork(actor: AuthUser, req: AdminCreateCardRequest): CardSummary {
        val (created, project, projectCards) = createCardInternal(actor, req, isAdmin = false)
        val activeSessions = sessions.listActiveByProject(project.id)
        val activeUsers = users.findByIds(activeSessions.map { it.userId }.distinct())
        val (claimable, _) = evaluateClaimability(
            project,
            created,
            projectCards.associateBy { it.code },
            projectCards.associateBy { it.id },
            activeSessions,
            activeUsers,
        )
        return CardSummary(
            id = created.id,
            projectId = created.projectId,
            code = created.code,
            title = created.title,
            kind = created.kind,
            status = created.status,
            priority = created.priority,
            dependsOn = created.dependsOn,
            ownedPaths = created.ownedPaths,
            targetPath = created.targetPath,
            splitDepth = created.splitDepth,
            invalidStatementStreak = 0,
            claimable = claimable,
            activeSession = null,
            updatedAt = created.updatedAt,
        )
    }

    suspend fun createCardDetailForAdmin(admin: AuthUser, req: AdminCreateCardRequest): CardDetail {
        projectAdmins.requireProjectAdmin(admin, req.projectId)
        val (created, project, projectCards) = createCardInternal(admin, req, isAdmin = true)
        return buildCardDetail(project, created, allCards = projectCards)
    }

    suspend fun rollbackOrReopenCard(
        admin: AuthUser,
        rawId: String,
        projectIdParam: String?,
        req: AdminRollbackDecisionRequest,
    ): AdminCardStateView {
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        projectAdmins.requireProjectAdmin(admin, project.id)
        val action = req.action.lowercase()

        when (action) {
            "rollback_to_genesis" -> {
                if (card.kind != CardKind.TERMINAL) {
                    finishCall(HttpStatus.BadRequest.subStatus("仅 TERMINAL 卡片支持 rollback_to_genesis"))
                }
                cardSplitService.rollbackTerminalToGenesis(project, card, req.reason ?: "Admin rolled back to GENESIS")
            }
            "rollback_split" -> {
                val sid = card.createdBySplitId ?: finishCall(HttpStatus.BadRequest.subStatus("该卡片没有关联的父拆卡记录"))
                cardSplitService.adminRollbackSplit(project.id, sid, req.reason ?: "Admin rolled back split")
            }
            "reopen" -> {
                val nextStatus = SqlDatabase.tx {
                    val lockedProject = projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
                    val fresh = cards.findById(card.id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
                    if (fresh.status.isVoided()) {
                        finishCall(HttpStatus.InvalidSessionState.subStatus("已作废卡片 (${fresh.status}) 不可直接 reopen"))
                    }
                    if (fresh.kind == CardKind.GENESIS && cards.findActiveTerminal(project.id) != null) {
                        finishCall(HttpStatus.Conflict.subStatus("项目已存在活跃 TERMINAL 卡片，请先对 TERMINAL 执行 rollback_to_genesis"))
                    }
                    if (fresh.kind == CardKind.TERMINAL && cards.findActiveTerminal(project.id)?.let { it.id != fresh.id } == true) {
                        finishCall(HttpStatus.Conflict.subStatus("项目已存在另一张活跃 TERMINAL 卡片"))
                    }
                    if (sessions.findActiveByCard(fresh.id) != null) {
                        finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，无法直接 reopen"))
                    }
                    cardFeedbacks.markResolvedForCard(fresh.id)
                    val projectCards = cards.listByProject(project.id).associateBy { it.code }
                    val depsDone = fresh.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isDependencySatisfied() == true }
                    val targetStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
                    cards.updateStatus(
                        id = fresh.id,
                        status = targetStatus,
                        clearCompletion = true,
                    )
                    cards.refreshBlockedToReady(project.id)
                    if (fresh.kind == CardKind.TERMINAL && lockedProject.status == ProjectStatus.COMPLETED) {
                        projects.updateProject(project.id, status = ProjectStatus.ACTIVE)
                    } else {
                        projects.bumpStateVersion(project.id)
                    }
                    cardFeedbacks.create(fresh.id, admin.id, FeedbackKind.HUMAN_NOTE, "ADMIN_REOPEN", req.reason ?: "Admin reopened card")
                    targetStatus
                }
                snapshotService.notifyChanged(project.id)
                return AdminCardStateView(id = card.id.value, status = nextStatus.name)
            }
            else -> finishCall(HttpStatus.BadRequest.subStatus("未知 action: ${req.action}"))
        }
        return AdminCardStateView(id = card.id.value, status = (cards.findById(card.id)?.status ?: card.status).name)
    }

    suspend fun getApprovalContext(
        actor: AuthUser,
        rawId: String,
        projectIdParam: String?,
    ): CardApprovalContextResponse {
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        if (!actor.permission.isAdmin() && !actor.canApproveTerminal && !projectAdmins.isProjectAdmin(project.id, actor.id)) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获该项目审批权限 (canApproveTerminal=false)"))
        }
        val allCards = cards.listByProject(project.id)
        val manifest = sourceStore.currentManifest(project.id)
        val feedbacks = sessionLifecycle.loadFeedbackViews(card.id)
        val brief = ApprovalCardBrief(
            description = card.description,
            targetPath = card.targetPath,
            feedbacks = feedbacks,
        )

        val targetPath = card.targetPath
        val targetFile = if (!targetPath.isNullOrBlank() && card.targetCode != null) {
            ApprovalReviewFile(
                path = targetPath,
                content = card.targetCode,
            )
        } else null

        val specFiles = manifest.entries
            .filter { (p, _) -> p.startsWith("src/Specs/") && p.endsWith(".lean") }
            .sortedBy { it.key }
            .map { (p, entry) ->
                val bytes = sourceStore.readObjectBytes(entry.sha256)
                ApprovalReviewFile(
                    path = p,
                    content = bytes.toString(Charsets.UTF_8),
                )
            }

        val specCards = allCards
            .filter { !it.status.isVoided() && it.kind == CardKind.SPEC }
            .sortedBy { it.code }
            .map { sc ->
                ApprovalSpecCardBrief(
                    code = sc.code,
                    status = sc.status,
                    ownedPaths = sc.ownedPaths,
                )
            }

        val genesisReview = allCards.firstOrNull { it.id == project.genesisCardId }?.reviewSummary
        return CardApprovalContextResponse(
            card = brief,
            targetFile = targetFile,
            specFiles = specFiles,
            specCards = specCards,
            genesisReview = genesisReview,
        )
    }

    suspend fun approveTerminal(
        actor: AuthUser,
        rawId: String,
        projectIdParam: String?,
        req: AdminApproveTerminalRequest,
    ): CardDetail {
        val (card, project) = resolveCardWithProject(rawId, projectIdParam)
        if (!actor.permission.isAdmin() && !actor.canApproveTerminal && !projectAdmins.isProjectAdmin(project.id, actor.id)) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获该项目 TERMINAL 审批权限 (canApproveTerminal=false)"))
        }
        if (card.kind != CardKind.TERMINAL) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 TERMINAL 卡片需要审批"))
        }

        data class ApproveOutcome(
            val jobsAffected: Boolean,
            val project: ProjectRecord,
            val card: CardRecord,
            val allCards: List<CardRecord>?,
        )
        val cancelEffects = mutableListOf<CancelJobEffect>()
        val outcome = SqlDatabase.tx {
            val lockedProject = projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
            val freshCard = cards.findById(card.id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (freshCard.status != CardStatus.PENDING_APPROVAL) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("TERMINAL 卡片当前状态为 ${freshCard.status}，无法审批"))
            }
            if (req.approved) {
                val allCardsList = cards.listByProject(lockedProject.id)
                val projectCards = allCardsList.associateBy { it.code }
                val depsDone = freshCard.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isDependencySatisfied() == true }
                val nextStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
                cards.updateStatus(freshCard.id, nextStatus)
                if (!req.reason.isNullOrBlank()) {
                    cardFeedbacks.create(freshCard.id, actor.id, FeedbackKind.HUMAN_NOTE, "APPROVED", req.reason)
                }
                projects.bumpStateVersion(lockedProject.id)
                val updated = freshCard.copy(status = nextStatus)
                val nextList = allCardsList.map { if (it.id == freshCard.id) updated else it }
                ApproveOutcome(false, lockedProject, updated, nextList)
            } else {
                cardSplitService.rollbackTerminalInTx(
                    lockedProject,
                    freshCard,
                    req.reason ?: "Rejected by ${actor.username}",
                    cancelEffects,
                )
                val refreshedProject = projects.findById(lockedProject.id) ?: lockedProject
                val refreshedCard = cards.findById(freshCard.id) ?: freshCard.copy(status = CardStatus.CANCELED)
                ApproveOutcome(true, refreshedProject, refreshedCard, null)
            }
        }
        if (cancelEffects.isNotEmpty()) {
            cardSplitService.dispatchCancelEffects(cancelEffects)
        }
        snapshotService.notifyChanged(project.id)
        if (outcome.jobsAffected) snapshotService.notifyJobsChanged()
        return buildCardDetail(
            project = outcome.project,
            card = outcome.card,
            allCards = outcome.allCards,
        )
    }
}
