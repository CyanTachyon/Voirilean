package dev.voirilyn.voirilean.jobs

import dev.voirilyn.voirilean.config.jobConfig
import dev.voirilyn.voirilean.dashboard.PanelSnapshotService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.*
import dev.voirilyn.voirilean.route.utils.finishCall
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.HttpStatus

/**
 * Unified domain service for card queries, claimability evaluation, creation, editing (with full DAG
 * cycle validation), reopen/rollback, archiving, and TERMINAL approval.
 */
class CardService(
    private val projects: Projects,
    private val cards: Cards,
    private val cardFeedbacks: CardFeedbacks,
    private val sessions: Sessions,
    private val users: Users,
    private val sourceStore: SourceStore,
    private val projectService: ProjectService,
    private val sessionLifecycle: SessionLifecycleService,
    private val splitRollbackService: SplitRollbackService,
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

    suspend fun resolveCardByIdOrCode(rawId: String, projectIdParam: String?): CardRecord {
        val card = if (rawId.contains(':')) {
            cards.findById(CardId(rawId))
        } else {
            val project = projectService.resolveProjectOrFail(projectIdParam)
            cards.findByProjectAndCode(project.id, rawId)
        }
        return card ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
    }

    fun evaluateClaimability(
        project: ProjectRecord,
        card: CardRecord,
        allByCode: Map<String, CardRecord>,
        allById: Map<CardId, CardRecord>,
        activeSessions: List<SessionRecord>,
        activeUsers: Map<UserId, UserRecord>,
    ): Pair<Boolean, String?> {
        if (project.status == ProjectStatus.ARCHIVED) {
            return false to "项目已归档，禁止领取任务"
        }
        if (card.status.isTerminalComplete()) return false to "任务已完成"
        if (card.status.isVoided()) return false to "任务已作废 (${card.status})"
        if (card.status == CardStatus.PENDING_APPROVAL) return false to "TERMINAL 卡片等待审批 (PENDING_APPROVAL)"
        if (card.status == CardStatus.NEEDS_HUMAN_REVIEW) return false to "卡片等待人工介入 (NEEDS_HUMAN_REVIEW)"

        val act = activeSessions.firstOrNull { it.cardId == card.id }
        if (act != null) {
            val uname = activeUsers[act.userId]?.username ?: act.userId.toString()
            return false to "已被用户 $uname 领取"
        }
        val missingDeps = card.dependsOn.map { CardId(it).cardCode() }.filter { code ->
            allByCode[code]?.status?.isTerminalComplete() != true
        }
        if (missingDeps.isNotEmpty()) {
            return false to "前置依赖未完成: ${missingDeps.joinToString(", ")}"
        }
        val myCodePaths = CardGraphValidator.ownedCodePaths(card.ownedPaths)
        val pathConflict = activeSessions.firstOrNull { s ->
            s.cardId != card.id && allById[s.cardId]?.let { other ->
                CardGraphValidator.pathsOverlap(myCodePaths, CardGraphValidator.ownedCodePaths(other.ownedPaths))
            } == true
        }
        if (pathConflict != null) {
            return false to "路径与活跃任务 ${pathConflict.cardId.cardCode()} 重叠"
        }
        if (card.status != CardStatus.READY) {
            return false to "任务状态为 ${card.status}"
        }
        return true to null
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
        val activeUsers = users.findByIds(liveSessions.map { it.userId }.distinct())
        val act = liveSessions.firstOrNull { it.cardId == card.id }

        val depsView = card.dependsOn.map { dep ->
            val code = CardId(dep).cardCode()
            val dc = allByCode[code]
            CardDependencyView(dc?.id ?: CardId.of(project.id, code), code, dc?.title ?: code, dc?.status ?: CardStatus.PLANNED)
        }
        val (claimable, reason) = evaluateClaimability(project, card, allByCode, allById, liveSessions, activeUsers)

        return CardDetail(
            id = card.id,
            projectId = card.projectId,
            code = card.code,
            title = card.title,
            kind = card.kind,
            groupCode = card.groupCode,
            status = card.status,
            priority = card.priority,
            scope = card.scope,
            description = card.description,
            dependsOn = depsView,
            ownedPaths = card.ownedPaths,
            deliverables = card.deliverables,
            notesPaths = card.notesPaths,
            targetPath = card.targetPath,
            targetCode = card.targetCode,
            splitDepth = card.splitDepth,
            createdBySplitId = card.createdBySplitId,
            invalidStatementStreak = card.invalidStatementStreak,
            claimable = claimable,
            unclaimableReason = reason,
            activeSession = act?.let { s ->
                ActiveSessionBrief(s.id, s.userId, activeUsers[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
            },
            feedbacks = sessionLifecycle.loadFeedbackViews(card.id),
            reviewSummary = card.reviewSummary,
            resultRevisionId = card.resultRevisionId,
            createdAt = card.createdAt,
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

        fun toSummary(card: CardRecord, claimable: Boolean): CardSummary {
            val act = activeByCard[card.id]
            return CardSummary(
                id = card.id,
                projectId = card.projectId,
                code = card.code,
                title = card.title,
                kind = card.kind,
                groupCode = card.groupCode,
                status = card.status,
                priority = card.priority,
                dependsOn = card.dependsOn,
                ownedPaths = card.ownedPaths,
                targetPath = card.targetPath,
                splitDepth = card.splitDepth,
                invalidStatementStreak = card.invalidStatementStreak,
                claimable = claimable,
                activeSession = act?.let { s ->
                    ActiveSessionBrief(s.id, s.userId, userMap[s.userId]?.username ?: "user#${s.userId}", s.state, s.expiresAt)
                },
                updatedAt = card.updatedAt,
            )
        }

        if (readyOnly) {
            val filtered = projectCardsList
                .filter {
                    (statuses.isNullOrEmpty() || it.status in statuses) &&
                        (kind == null || it.kind == kind) &&
                        (group == null || it.groupCode == group) &&
                        (search.isNullOrBlank() || it.code.contains(search, true) || it.title.contains(search, true)) &&
                        evaluateClaimability(project, it, allByCode, allById, activeSessions, userMap).first
                }
                .sortedWith(compareByDescending<CardRecord> { it.priority }.thenBy { it.code })
            val pageList = filtered.drop(begin.toInt()).take(count)
            return Slice(filtered.size.toLong(), begin, pageList.map { toSummary(it, claimable = true) })
        }

        val slice = cards.listCards(
            projectId = project.id,
            statuses = statuses,
            kind = kind,
            groupCode = group,
            search = search,
            begin = begin,
            count = count,
        )
        return slice.map { card ->
            val claimable = evaluateClaimability(project, card, allByCode, allById, activeSessions, userMap).first
            toSummary(card, claimable)
        }
    }

    suspend fun getCardDetail(rawId: String, projectIdParam: String?): CardDetail {
        val card = resolveCardByIdOrCode(rawId, projectIdParam)
        val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        return buildCardDetail(project, card)
    }

    suspend fun createCard(actor: AuthUser, req: AdminCreateCardRequest, isAdmin: Boolean): Pair<CardRecord, ProjectRecord> {
        if (!isAdmin && !actor.permission.isAdmin() && !actor.canCreateCard) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获授权创建任务卡 (canCreateCard=false)"))
        }
        if (!CARD_CODE_REGEX.matches(req.code)) {
            finishCall(HttpStatus.BadRequest.subStatus("无效卡片代号: ${req.code}"))
        }
        if (!isAdmin) {
            if (req.code == "GENESIS" || req.code == "TERMINAL") {
                finishCall(HttpStatus.BadRequest.subStatus("无效或保留卡片代号: ${req.code}"))
            }
            if (req.kind == CardKind.GENESIS || req.kind == CardKind.TERMINAL || req.kind == CardKind.SPEC) {
                finishCall(HttpStatus.BadRequest.subStatus("GENESIS / TERMINAL / SPEC 卡片不允许通过此接口创建，请使用 split 或 submit_terminal"))
            }
            if (req.targetCode.isNullOrBlank()) {
                finishCall(HttpStatus.BadRequest.subStatus("自主建卡必须提供非空 Lean targetCode"))
            }
        }

        val cleanOwned = runCatching {
            if (isAdmin) CardGraphValidator.validateOwnedPaths(req.ownedPaths, req.code, req.kind)
            else CardGraphValidator.validateOwnedImplPaths(req.ownedPaths, req.code)
        }.getOrElse { finishCall(HttpStatus.BadRequest.subStatus(it.message ?: "ownedPaths 不合法")) }

        var targetPath: String? = null
        if (!req.targetCode.isNullOrBlank()) {
            targetPath = "src/Targets/${req.code}.lean"
            validateTargetCode(req.code, req.targetCode)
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
                for (sp in specOwned) {
                    if (sp in mainlineFiles) {
                        finishCall(HttpStatus.Conflict.subStatus("Spec 文件 '$sp' 已存在于主线"))
                    }
                    if (CardGraphValidator.pathsOverlap(listOf(sp), existingSpecs)) {
                        finishCall(HttpStatus.Conflict.subStatus("Spec 路径 '$sp' 与已有卡片冲突"))
                    }
                }
            }

            val allByCode = allCardsList.associateBy { it.code }
            val normDeps = req.dependsOn.map { CardId(it.trim()).cardCode() }.distinct()
            val unknownDeps = normDeps.filter { it !in allByCode || allByCode[it]!!.status.isVoided() }
            if (unknownDeps.isNotEmpty()) {
                finishCall(HttpStatus.BadRequest.subStatus("未知或已作废前置依赖: ${unknownDeps.joinToString(", ")}"))
            }
            val depsDone = normDeps.all { allByCode[it]?.status?.isTerminalComplete() == true }
            val initialStatus = if (isAdmin) {
                if (req.status == CardStatus.READY && !depsDone) CardStatus.BLOCKED else req.status
            } else {
                if (depsDone) CardStatus.READY else CardStatus.BLOCKED
            }
            val deliverables = req.deliverables ?: cleanOwned.filter {
                it.startsWith("src/Impl/") || (req.kind == CardKind.SPEC && it.startsWith("src/Specs/"))
            }

            val created = cards.insertCard(
                projectId = project.id,
                code = req.code,
                title = req.title,
                kind = req.kind,
                groupCode = req.groupCode,
                status = initialStatus,
                priority = req.priority,
                scope = req.scope,
                description = req.description,
                dependsOn = normDeps,
                ownedPaths = cleanOwned,
                deliverables = deliverables,
                targetPath = targetPath,
                targetCode = req.targetCode,
                createdBy = actor.id,
            )
            projects.bumpStateVersion(project.id)
            created to project
        }
        snapshotService.notifyChanged(result.second.id)
        return result
    }

    suspend fun createCardSummaryForWork(actor: AuthUser, req: AdminCreateCardRequest): CardSummary {
        val (created, project) = createCard(actor, req, isAdmin = false)
        val projectCards = cards.listByProject(project.id)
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
            groupCode = created.groupCode,
            status = created.status,
            priority = created.priority,
            dependsOn = created.dependsOn,
            ownedPaths = created.ownedPaths,
            targetPath = created.targetPath,
            splitDepth = created.splitDepth,
            invalidStatementStreak = created.invalidStatementStreak,
            claimable = claimable,
            activeSession = null,
            updatedAt = created.updatedAt,
        )
    }

    suspend fun createCardDetailForAdmin(admin: AuthUser, req: AdminCreateCardRequest): CardDetail {
        val (created, project) = createCard(admin, req, isAdmin = true)
        return buildCardDetail(project, created)
    }

    suspend fun updateCard(cardId: CardId, req: AdminUpdateCardRequest): CardRecord {
        val existing = cards.findById(cardId) ?: finishCall(HttpStatus.NotFound)
        val cleanOwned = req.ownedPaths?.let {
            runCatching { CardGraphValidator.validateOwnedPaths(it, existing.code, req.kind ?: existing.kind) }
                .getOrElse { e -> finishCall(HttpStatus.BadRequest.subStatus(e.message ?: "ownedPaths 不合法")) }
        }
        req.targetCode?.let { validateTargetCode(existing.code, it) }

        val updated = SqlDatabase.tx {
            projects.lockForUpdate(existing.projectId) ?: finishCall(HttpStatus.NotFound)
            val fresh = cards.findById(cardId) ?: finishCall(HttpStatus.NotFound)
            if (cleanOwned != null && sessions.findActiveByCard(cardId) != null && cleanOwned != fresh.ownedPaths) {
                finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，不能修改 ownedPaths"))
            }

            val normalizedDeps = req.dependsOn?.let { rawDeps ->
                val norm = rawDeps.map { CardId(it.trim()).cardCode() }.distinct()
                if (fresh.code in norm) {
                    finishCall(HttpStatus.BadRequest.subStatus("卡片 ${fresh.code} 不能依赖自身"))
                }
                val allActive = cards.listByProject(fresh.projectId).filter { !it.status.isVoided() }.associateBy { it.code }
                val unknown = norm.filter { it !in allActive }
                if (unknown.isNotEmpty()) {
                    finishCall(HttpStatus.BadRequest.subStatus("未知或已作废前置依赖: ${unknown.joinToString(", ")}"))
                }
                // Full-graph cycle detection after updating fresh.code's dependencies
                val edges = allActive.mapValues { (code, c) ->
                    if (code == fresh.code) norm.toSet() else c.dependsOn.map { CardId(it).cardCode() }.toSet()
                }
                val visiting = hashSetOf<String>()
                val visited = hashSetOf<String>()
                fun dfs(node: String) {
                    if (node in visited) return
                    if (!visiting.add(node)) {
                        finishCall(HttpStatus.BadRequest.subStatus("依赖图存在循环依赖 (涉及卡片 '$node')"))
                    }
                    for (dep in edges[node].orEmpty()) {
                        if (dep in edges) dfs(dep)
                    }
                    visiting.remove(node)
                    visited.add(node)
                }
                for (n in edges.keys) dfs(n)
                norm
            }

            val newTargetPath = if (fresh.targetPath.isNullOrBlank() && req.targetCode != null) {
                "src/Targets/${fresh.code}.lean"
            } else null

            val patch = CardPatch(
                title = req.title,
                kind = req.kind,
                groupCode = req.groupCode,
                status = req.status,
                priority = req.priority,
                scope = req.scope,
                description = req.description,
                dependsOn = normalizedDeps,
                ownedPaths = cleanOwned,
                deliverables = req.deliverables,
                targetPath = newTargetPath,
                targetCode = req.targetCode,
            )
            val u = cards.updateCard(cardId, patch) ?: finishCall(HttpStatus.NotFound)
            cards.refreshBlockedToReady(u.projectId)
            projects.bumpStateVersion(u.projectId)
            u
        }
        snapshotService.notifyChanged(updated.projectId)
        return updated
    }

    suspend fun rollbackOrReopenCard(
        admin: AuthUser,
        rawId: String,
        projectIdParam: String?,
        req: AdminRollbackDecisionRequest,
    ): AdminCardStateView {
        val card = resolveCardByIdOrCode(rawId, projectIdParam)
        val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound)

        when (req.action.lowercase()) {
            "rollback_to_genesis" -> {
                if (card.kind != CardKind.TERMINAL) {
                    finishCall(HttpStatus.BadRequest.subStatus("仅 TERMINAL 卡片支持 rollback_to_genesis"))
                }
                splitRollbackService.rollbackTerminalToGenesis(project, card, req.reason ?: "Admin rolled back to GENESIS")
            }
            "rollback_split" -> {
                val sid = card.createdBySplitId ?: finishCall(HttpStatus.BadRequest.subStatus("该卡片没有关联的父拆卡记录"))
                splitRollbackService.adminRollbackSplit(project.id, sid, req.reason ?: "Admin rolled back split")
            }
            "reopen" -> {
                req.targetCode?.let { validateTargetCode(card.code, it) }
                SqlDatabase.tx {
                    projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
                    if (sessions.findActiveByCard(card.id) != null) {
                        finishCall(HttpStatus.Conflict.subStatus("任务正在活跃会话中，无法直接 reopen"))
                    }
                    if (req.targetCode != null) {
                        val newTp = if (card.targetPath.isNullOrBlank()) "src/Targets/${card.code}.lean" else null
                        cards.updateCard(card.id, CardPatch(targetPath = newTp, targetCode = req.targetCode))
                    }
                    cards.updateInvalidStreak(card.id, 0)
                    cardFeedbacks.markResolvedForCard(card.id)
                    val projectCards = cards.listByProject(project.id).associateBy { it.code }
                    val depsDone = card.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isTerminalComplete() == true }
                    cards.updateStatus(card.id, if (depsDone) CardStatus.READY else CardStatus.BLOCKED)
                    cardFeedbacks.create(project.id, card.id, admin.id, null, FeedbackKind.HUMAN_NOTE, "ADMIN_REOPEN", req.reason ?: "Admin reopened card")
                    projects.bumpStateVersion(project.id)
                }
            }
            else -> finishCall(HttpStatus.BadRequest.subStatus("未知 action: ${req.action}"))
        }
        snapshotService.notifyChanged(project.id)
        return AdminCardStateView(id = card.id.value, status = (cards.findById(card.id)?.status ?: card.status).name)
    }

    suspend fun archiveCard(cardId: CardId): AdminCardStateView {
        val archCard = cards.findById(cardId) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
        SqlDatabase.tx {
            projects.lockForUpdate(archCard.projectId) ?: finishCall(HttpStatus.NotFound)
            if (sessions.findActiveByCard(cardId) != null) {
                finishCall(HttpStatus.Conflict.subStatus("无法归档正在进行的任务卡"))
            }
            cards.updateStatus(cardId, CardStatus.ARCHIVED)
            projects.bumpStateVersion(archCard.projectId)
        }
        snapshotService.notifyChanged(archCard.projectId)
        return AdminCardStateView(id = cardId.value, status = CardStatus.ARCHIVED.name)
    }

    suspend fun getApprovalContext(
        actor: AuthUser,
        rawId: String,
        projectIdParam: String?,
    ): CardApprovalContextResponse {
        if (!actor.permission.isAdmin() && !actor.canApproveTerminal) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获审批权限 (canApproveTerminal=false)"))
        }
        val card = resolveCardByIdOrCode(rawId, projectIdParam)
        val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound.subStatus("项目不存在"))
        val allCards = cards.listByProject(project.id)
        val manifest = sourceStore.currentManifest(project.id)
        val detail = buildCardDetail(project, card, allCards = allCards)

        val targetFile = if (!card.targetPath.isNullOrBlank() && card.targetCode != null) {
            val bytes = card.targetCode.toByteArray(Charsets.UTF_8)
            ApprovalReviewFile(
                path = card.targetPath,
                content = card.targetCode,
                sha256 = FileUtils.sha256Hex(bytes),
                size = bytes.size.toLong(),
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
                    sha256 = entry.sha256,
                    size = entry.size,
                )
            }

        val specCards = allCards
            .filter { !it.status.isVoided() && it.kind == CardKind.SPEC }
            .sortedBy { it.code }
            .map { sc ->
                ApprovalSpecCardBrief(
                    code = sc.code,
                    title = sc.title,
                    status = sc.status,
                    ownedPaths = sc.ownedPaths,
                    targetPath = sc.targetPath,
                )
            }

        val genesisReview = project.genesisCardId?.let { gid -> allCards.firstOrNull { it.id == gid }?.reviewSummary }
        return CardApprovalContextResponse(
            card = detail,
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
        if (!actor.permission.isAdmin() && !actor.canApproveTerminal) {
            finishCall(HttpStatus.Forbidden.subStatus("当前用户未获 TERMINAL 审批权限 (canApproveTerminal=false)"))
        }
        val card = resolveCardByIdOrCode(rawId, projectIdParam)
        if (card.kind != CardKind.TERMINAL) {
            finishCall(HttpStatus.BadRequest.subStatus("只有 TERMINAL 卡片需要审批"))
        }
        val project = projects.findById(card.projectId) ?: finishCall(HttpStatus.NotFound)

        val rejected = SqlDatabase.tx {
            projects.lockForUpdate(project.id) ?: finishCall(HttpStatus.NotFound)
            val freshCard = cards.findById(card.id) ?: finishCall(HttpStatus.NotFound.subStatus("任务卡不存在"))
            if (freshCard.status != CardStatus.PENDING_APPROVAL) {
                finishCall(HttpStatus.InvalidSessionState.subStatus("TERMINAL 卡片当前状态为 ${freshCard.status}，无法审批"))
            }
            if (req.approved) {
                val projectCards = cards.listByProject(project.id).associateBy { it.code }
                val depsDone = freshCard.dependsOn.all { projectCards[CardId(it).cardCode()]?.status?.isTerminalComplete() == true }
                val nextStatus = if (depsDone) CardStatus.READY else CardStatus.BLOCKED
                cards.approveTerminal(freshCard.id, nextStatus)
                if (!req.reason.isNullOrBlank()) {
                    cardFeedbacks.create(project.id, freshCard.id, actor.id, null, FeedbackKind.HUMAN_NOTE, "APPROVED", req.reason)
                }
                projects.bumpStateVersion(project.id)
                null
            } else {
                freshCard
            }
        }
        if (rejected != null) {
            splitRollbackService.rollbackTerminalToGenesis(
                project,
                rejected,
                req.reason ?: "Rejected by ${actor.username}",
            )
        }
        snapshotService.notifyChanged(project.id)
        val updated = cards.findById(card.id)!!
        return buildCardDetail(project, updated)
    }
}
