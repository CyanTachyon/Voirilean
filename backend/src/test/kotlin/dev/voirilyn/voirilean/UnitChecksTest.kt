package dev.voirilyn.voirilean

import com.sun.net.httpserver.HttpServer
import kotlin.test.Test
import dev.voirilyn.voirilean.agent.AgentCrypto
import dev.voirilyn.voirilean.agent.AgentUrlGuard
import dev.voirilyn.voirilean.config.ConfigLoader
import dev.voirilyn.voirilean.config.IsolationMode
import dev.voirilyn.voirilean.config.JobConfig
import dev.voirilyn.voirilean.config.RuntimeConfig
import dev.voirilyn.voirilean.config.WorkerServerUrls
import dev.voirilyn.voirilean.dashboard.LeaderboardService
import dev.voirilyn.voirilean.dashboard.LeanSourceIndexer
import dev.voirilyn.voirilean.dashboard.MonitorWorkloadBundle
import dev.voirilyn.voirilean.dashboard.ProjectCodeStatsService
import dev.voirilyn.voirilean.dashboard.UsageStatsService
import dev.voirilyn.voirilean.dataClass.*
import dev.voirilyn.voirilean.database.AgentRuns
import dev.voirilyn.voirilean.database.AgentUsageHourly
import dev.voirilyn.voirilean.database.Cards
import dev.voirilyn.voirilean.database.Jobs
import dev.voirilyn.voirilean.database.Projects
import dev.voirilyn.voirilean.database.Sessions
import dev.voirilyn.voirilean.database.utils.likePattern
import org.jetbrains.exposed.sql.QueryBuilder
import dev.voirilyn.voirilean.dispatch.JobDispatcher
import dev.voirilyn.voirilean.dispatch.TelemetryStore
import dev.voirilyn.voirilean.dispatch.WorkerRegistry
import dev.voirilyn.voirilean.jobs.CardGraphValidator
import dev.voirilyn.voirilean.jobs.JobAttemptProgressTracker
import dev.voirilyn.voirilean.mcp.McpProtocol
import dev.voirilyn.voirilean.mcp.McpService
import dev.voirilyn.voirilean.mcp.McpToolSchemas
import dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
import dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson
import dev.voirilyn.voirilean.plugin.contentNegotiation.wsJson
import dev.voirilyn.voirilean.route.requireWorkspaceVersion
import dev.voirilyn.voirilean.route.resolveFrontendRootDir
import dev.voirilyn.voirilean.route.utils.CallFinish
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import dev.voirilyn.voirilean.source.ContentAddressedStore
import dev.voirilyn.voirilean.source.GitMirrorService
import dev.voirilyn.voirilean.source.InternalDepSpec
import dev.voirilyn.voirilean.source.LakefileToml
import dev.voirilyn.voirilean.source.LeanImportsGenerator
import dev.voirilyn.voirilean.source.ProjectDocsService
import dev.voirilyn.voirilean.source.SourceChecks
import dev.voirilyn.voirilean.source.SourceStore
import dev.voirilyn.voirilean.storage.BuildArtifactStore
import dev.voirilyn.voirilean.storage.JobLogStore
import dev.voirilyn.voirilean.utils.FileUtils
import dev.voirilyn.voirilean.utils.LruCache
import dev.voirilyn.voirilean.worker.AgentSandboxManager
import dev.voirilyn.voirilean.worker.ArtifactBatchCodec
import dev.voirilyn.voirilean.worker.ArtifactFileRef
import dev.voirilyn.voirilean.worker.BlobCache
import dev.voirilyn.voirilean.worker.BlobFetchHub
import dev.voirilyn.voirilean.worker.BuildArtifactLayout
import dev.voirilyn.voirilean.worker.BuildSeedCache
import dev.voirilyn.voirilean.worker.CgroupGuard
import dev.voirilyn.voirilean.worker.ModuleArtifactBundle
import dev.voirilyn.voirilean.worker.ProcessRunner
import dev.voirilyn.voirilean.worker.SystemSampler
import dev.voirilyn.voirilean.worker.ToolchainManager
import dev.voirilyn.voirilean.worker.VerifiedArtifactManifestDto
import dev.voirilyn.voirilean.worker.VerifiedArtifactStageRequest
import dev.voirilyn.voirilean.worker.WorkerEngine
import dev.voirilyn.voirilean.worker.WorkerSelfUpdate
import dev.voirilyn.voirilean.worker.WorkerSyncCoordinator
import dev.voirilyn.voirilean.worker.WorkerTransport
import dev.voirilyn.voirilean.worker.WorkerWsClient
import dev.voirilyn.voirilean.workspace.WorkerBundlePlatform
import dev.voirilyn.voirilean.workspace.WorkerBundleService
import dev.voirilyn.voirilean.workspace.WorkspaceZipBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import kotlinx.serialization.encodeToString
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.TreeSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.abs

private fun assertTrue(cond: Boolean, msg: String) {
    if (!cond) throw AssertionError("Assertion failed: $msg")
}

private inline fun <reified T : Throwable> assertThrows(msg: String, block: () -> Unit): T {
    try {
        block()
    } catch (e: Throwable) {
        if (e is T) return e
        throw AssertionError("$msg (threw unexpected ${e.javaClass.name}: ${e.message})", e)
    }
    throw AssertionError("Assertion failed (expected ${T::class.simpleName}): $msg")
}

private fun sampleProject(
    id: String = "demo",
    status: ProjectStatus = ProjectStatus.ACTIVE,
    config: ProjectPolicyConfig = ProjectPolicyConfig(),
    createdAt: Instant = Instant.fromEpochMilliseconds(0L),
): ProjectRecord = ProjectRecord(
    id = ProjectId(id),
    moduleRoot = LeanImportsGenerator.defaultModuleRootFromSlug(id),
    title = id,
    goal = "Goal",
    status = status,
    leanToolchain = "leanprover/lean4:v4.16.0",
    runtimeEnvHash = "0".repeat(64),
    config = config,
    headRevisionSeq = 1L,
    headLeanRevisionSeq = 1L,
    stateVersion = 1L,
    createdAt = createdAt,
)

private fun sampleWorkerNode(
    id: WorkerNodeId,
    ownerUserId: UserId? = null,
    nodeName: String = "node",
    isBuiltinCentral: Boolean = false,
    remoteAddress: String? = "127.0.0.1",
    osPlatform: String? = "Linux x86_64",
    cpuCores: Int = 8,
): WorkerNodeRecord = WorkerNodeRecord(
    id = id,
    ownerUserId = ownerUserId,
    nodeName = nodeName,
    isBuiltinCentral = isBuiltinCentral,
    enabled = true,
    configuredSlots = 4,
    trusted = true,
    allowDiagnostic = true,
    allowTypecheck = true,
    allowAcceptance = true,
    preferRemoteForDiagnostic = true,
    readyEnvs = emptyList(),
    failedEnvs = emptyMap(),
    envVersions = emptyMap(),
    remoteAddress = remoteAddress,
    osPlatform = osPlatform,
    cpuCores = cpuCores,
    memoryTotalBytes = 32L * 1024 * 1024 * 1024,
    diskTotalBytes = 200L * 1024 * 1024 * 1024,
)

private fun validateSplitHelper(
    projectId: String,
    parentCode: String,
    parentKind: CardKind = CardKind.TERMINAL,
    maxChildren: Int = 32,
    maxDepth: Int = 10,
    existingMainlinePaths: Set<String> = setOf("OVERVIEW.md"),
    req: SplitCardRequest,
): CardGraphValidator.ValidatedSplit {
    val now = Clock.System.now()
    val project = sampleProject(
        id = projectId,
        config = ProjectPolicyConfig(maxChildrenPerSplit = maxChildren, maxSplitDepth = maxDepth),
    )
    val modRoot = project.moduleRoot
    val parent = CardRecord(
        id = CardId.of(project.id, parentCode),
        projectId = project.id,
        code = parentCode,
        title = "Parent",
        kind = parentKind,
        status = CardStatus.READY,
        priority = 100,
        description = "",
        dependsOn = emptyList(),
        ownedPaths = if (parentKind == CardKind.SPEC) {
            listOf("src/$modRoot/Specs/Parent.lean", "notes/$parentCode.tex")
        } else {
            listOf("src/$modRoot/Impl/Main.lean", "notes/$parentCode.tex")
        },
        targetCode = if (parentKind == CardKind.GENESIS) null else "example : True := trivial",
        splitDepth = 0,
        createdBySplitId = null,
        reviewSummary = null,
        completedAt = null,
        updatedAt = now,
    )
    return CardGraphValidator.validateSplit(project, parent, listOf(parent), existingMainlinePaths, req)
}

private fun validateReSplitRetainsHistoryHelper(req: SplitCardRequest): CardGraphValidator.ValidatedSplit {
    val now = Clock.System.now()
    val project = sampleProject("demo")
    val pid = project.id
    val modRoot = project.moduleRoot
    val a1 = CardRecord(
        id = CardId.of(pid, "A1"), projectId = pid, code = "A1", title = "Completed Child",
        kind = CardKind.PROOF, status = CardStatus.COMPLETED, priority = 10, description = "",
        dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/A1.lean", "notes/A1.tex"),
        targetCode = "example : True := trivial", splitDepth = 1, createdBySplitId = null,
        reviewSummary = null, completedAt = now, updatedAt = now,
    )
    val a2 = CardRecord(
        id = CardId.of(pid, "A2"), projectId = pid, code = "A2", title = "Errored Child",
        kind = CardKind.PROOF, status = CardStatus.ERROR, priority = 10, description = "",
        dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/A2.lean", "notes/A2.tex"),
        targetCode = "example : True := trivial", splitDepth = 1, createdBySplitId = null,
        reviewSummary = null, completedAt = null, updatedAt = now,
    )
    val otherErr = CardRecord(
        id = CardId.of(pid, "OTHER_ERR"), projectId = pid, code = "OTHER_ERR", title = "Unrelated Errored Card",
        kind = CardKind.PROOF, status = CardStatus.ERROR, priority = 10, description = "",
        dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/OtherErr.lean", "notes/OTHER_ERR.tex"),
        targetCode = "example : True := trivial", splitDepth = 0, createdBySplitId = null,
        reviewSummary = null, completedAt = null, updatedAt = now,
    )
    val parent = CardRecord(
        id = CardId.of(pid, "A"), projectId = pid, code = "A", title = "Parent A",
        kind = CardKind.PROOF, status = CardStatus.READY, priority = 100, description = "",
        dependsOn = listOf("A1", "A2"), ownedPaths = listOf("src/$modRoot/Impl/A.lean", "notes/A.tex"),
        targetCode = "example : True := trivial", splitDepth = 0, createdBySplitId = null,
        reviewSummary = null, completedAt = null, updatedAt = now,
    )
    return CardGraphValidator.validateSplit(project, parent, listOf(parent, a1, a2, otherErr), setOf("OVERVIEW.md"), req)
}

private fun checkMaintenanceTargetLockHelper(activeCode: String, candidateCode: String): CardGraphValidator.ClaimCheckResult {
    val now = Clock.System.now()
    val proj = sampleProject("demo")
    val pid = proj.id
    val modRoot = proj.moduleRoot
    val c03 = CardRecord(
        id = CardId.of(pid, "C03"), projectId = pid, code = "C03", title = "Target Card",
        kind = CardKind.PROOF, status = CardStatus.READY, priority = 10, description = "",
        dependsOn = emptyList(), ownedPaths = listOf("src/$modRoot/Impl/C03.lean", "notes/C03.tex"),
        targetCode = "example : True := trivial", splitDepth = 0, createdBySplitId = null,
        reviewSummary = null, completedAt = null, updatedAt = now, hasTargetCode = true,
    )
    val fixC03 = CardRecord(
        id = CardId.of(pid, "FIX_C03"), projectId = pid, code = "FIX_C03", title = "Fix C03",
        kind = CardKind.MAINTENANCE, status = CardStatus.READY, priority = 200, description = "",
        dependsOn = emptyList(), ownedPaths = listOf("src/Targets/C03.lean", "notes/FIX_C03.tex"),
        targetCode = null, splitDepth = 0, createdBySplitId = null,
        reviewSummary = null, completedAt = null, updatedAt = now, hasTargetCode = false,
    )
    val byCode = mapOf("C03" to c03, "FIX_C03" to fixC03)
    val byId = mapOf(c03.id to c03, fixC03.id to fixC03)
    val activeCard = byCode.getValue(activeCode)
    val candidateCard = byCode.getValue(candidateCode)
    val activeSess = SessionRecord(
        id = SessionId("sess-test-1"), projectId = pid, cardId = activeCard.id, userId = UserId(1),
        state = SessionState.ACTIVE, failureReason = null, createdAt = now,
    )
    return CardGraphValidator.checkClaimable(proj, candidateCard, byCode, byId, listOf(activeSess), emptyMap())
}

private fun testSourceChecksMasking() {
    val sample = listOf(
        "-- sorry admit axiom in line comment",
        "/- outer /- nested sorry native_decide -/ still block comment axiom -/",
        "def label : String := \"sorry axiom implemented_by \\\"escaped\\\"\"",
        "theorem valid_one : 1 + 1 = 2 := by omega",
    ).joinToString("\n")
    val masked = SourceChecks.stripLeanCommentsAndStrings(sample)
    assertTrue("sorry" !in masked, "masked code must not contain sorry")
    assertTrue("axiom" !in masked, "masked code must not contain axiom")
    assertTrue("native_decide" !in masked, "masked code must not contain native_decide")
    assertTrue("implemented_by" !in masked, "masked code must not contain implemented_by")
    assertTrue("theorem valid_one" in masked, "masked code must preserve theorem declaration")

    val targetViolation = SourceChecks.scanTexts(
        mapOf("src/Targets/C01.lean" to "theorem foo : True := sorry\n"),
        listOf("sorry", "axiom"),
        setOf("src/Targets/C01.lean"), // Targets are NEVER exempt!
    )
    assertTrue(!targetViolation.passed, "src/Targets/* must never be exempt from forbidden tokens")

    var blobReads = 0
    val shaOk = "a".repeat(64)
    val manifest = mapOf("src/Demo/Impl/Cached.lean" to FileEntry(shaOk, 28L))
    val readObj: (String) -> ByteArray = { blobReads++; "theorem ok : True := trivial\n".toByteArray() }
    assertTrue(SourceChecks.scanManifest(manifest, readObj, listOf("sorry")).passed && blobReads == 1, "first scanManifest reads blob once")
    assertTrue(SourceChecks.scanManifest(manifest, readObj, listOf("sorry")).passed && blobReads == 1, "second identical scanManifest must hit LRU cache")
    assertTrue(SourceChecks.scanManifest(manifest, readObj, listOf("sorry", "admit")).passed && blobReads == 2, "changed forbiddenTokens must bypass prior cache key")

    val multiTok = SourceChecks.scanTexts(
        mapOf(
            "src/Demo/Impl/Clean.lean" to "theorem my_sorry_name : True := trivial\n",
            "src/Demo/Impl/ExemptIdent.lean" to "def aboutTargets : Nat := 1\ntheorem stub : True := sorry\n",
            "src/Demo/Impl/Multi.lean" to "theorem a : True := sorry\ntheorem b : True := by admit; sorry\n",
        ),
        listOf("sorry", "admit"),
        setOf("src/Demo/Impl/ExemptIdent.lean"),
    )
    assertTrue(!multiTok.passed && multiTok.checkedFiles == 2, "exempt clean file must not count in checkedFiles: $multiTok")
    assertTrue(
        multiTok.violations.map { Triple(it.line, it.token, it.path) } == listOf(
            Triple(1, "sorry", "src/Demo/Impl/Multi.lean"),
            Triple(2, "sorry", "src/Demo/Impl/Multi.lean"),
            Triple(2, "admit", "src/Demo/Impl/Multi.lean"),
        ),
        "multi-token per-line reporting must preserve line numbers and forbiddenTokens order: ${multiTok.violations}",
    )
    println("[PASS] SourceChecks comment/string masking, strict Target protection & manifest LRU cache")
}

private fun testFileUtilsPathSafety() {
    val ok = FileUtils.normalizeRelativePath("src/Impl/FeatureA.lean", false)
    assertTrue(ok == "src/Impl/FeatureA.lean", "valid path mismatch: $ok")

    val trimmedDir = FileUtils.normalizeRelativePath("docs/", true)
    assertTrue(trimmedDir == "docs", "dir path mismatch: $trimmedDir")

    val empty = FileUtils.normalizeRelativePath("", true)
    assertTrue(empty == "", "empty allowed path mismatch")

    val badInputs = listOf(
        "../secret.txt",
        "src/../../etc/passwd",
        "/etc/passwd",
        "a\\b.lean",
        "bad\u0000name.lean",
        "C:/windows/system32",
    )
    for (bad in badInputs) {
        val rejected = runCatching { FileUtils.normalizeRelativePath(bad, false) }
            .exceptionOrNull()
            ?.let { it is IllegalArgumentException || it is SecurityException } == true
        assertTrue(rejected, "unsafe path was not rejected: $bad")
    }
    println("[PASS] FileUtils path normalization & traversal guard")
}

private fun testContentAddressedStore() {
    val casDir = Files.createTempDirectory("vl-unit-cas")
    try {
        val cas = ContentAddressedStore(casDir.toFile())
        val payload = "Hello Voirilean Content-Addressed Store!".toByteArray(StandardCharsets.UTF_8)
        val entry = cas.put(payload)
        assertTrue(entry.size == payload.size.toLong(), "CAS entry size mismatch")
        assertTrue(cas.blobFile(entry.sha256).isFile, "CAS must report blob present after put")
        assertTrue(payload.contentEquals(cas.readBytes(entry.sha256)), "CAS readBytes mismatch")
        val second = cas.put(payload)
        assertTrue(entry.sha256 == second.sha256, "CAS dedup sha mismatch")
        assertThrows<IllegalArgumentException>("invalid sha256 must throw IllegalArgumentException") {
            cas.blobFile("../etc/passwd")
        }
    } finally {
        FileUtils.deleteRecursivelySafe(casDir.toFile())
    }
    println("[PASS] ContentAddressedStore put/read/dedup & sha256 validation")
}

private fun testCardGraphValidator() {
    val validReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S1", "Sub 1", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/S1.lean"), "example : True := trivial"),
            SplitChildSpec("S2", "Sub 2", CardKind.PROOF, 1, "", listOf("S1"), listOf("src/Demo/Impl/S2.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("S2"),
    )
    val ok = validateSplitHelper("demo", "SPEC_P", CardKind.SPEC, req = validReq)
    assertTrue(ok.children.size == 2, "valid planning DAG split should return 2 children")

    val cycleReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S1", "Sub 1", CardKind.PROOF, 1, "", listOf("S2"), listOf("src/Demo/Impl/S1.lean"), "example : True := trivial"),
            SplitChildSpec("S2", "Sub 2", CardKind.PROOF, 1, "", listOf("S1"), listOf("src/Demo/Impl/S2.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("S2"),
    )
    assertThrows<IllegalArgumentException>("cycle in split graph must be rejected") {
        validateSplitHelper("demo", "SPEC_P", CardKind.SPEC, req = cycleReq)
    }

    val danglingReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S1", "Sub 1", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/S1.lean"), "example : True := trivial"),
            SplitChildSpec("S2", "Sub 2", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/S2.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("S2"),
    )
    assertThrows<IllegalArgumentException>("dangling child not reaching parent sink must be rejected") {
        validateSplitHelper("demo", "SPEC_P", CardKind.SPEC, req = danglingReq)
    }

    val overlapReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S1", "Sub 1", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/Shared.lean"), "example : True := trivial"),
            SplitChildSpec("S2", "Sub 2", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/Shared.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("S1", "S2"),
    )
    assertThrows<IllegalArgumentException>("overlapping ownedPaths between concurrent siblings must be rejected") {
        validateSplitHelper("demo", "TERMINAL", req = overlapReq)
    }

    val sorryTargetReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S1", "Sub 1", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/S1.lean"), "theorem t : False := sorry"),
        ),
        rewireParentDependsOn = listOf("S1"),
    )
    assertThrows<IllegalArgumentException>("targetCode containing sorry must be rejected") {
        validateSplitHelper("demo", "TERMINAL", req = sorryTargetReq)
    }

    val genesisSpecReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec(
                "D01", "Core Defs", CardKind.SPEC, 10, "", emptyList(),
                listOf("src/Demo/Specs/CoreDefs.lean"),
                "import Demo.Specs.CoreDefs\ntheorem v : Demo.Specs.CoreDefs.Target 0 := Demo.Specs.CoreDefs.t0\n",
            )
        ),
        rewireParentDependsOn = listOf("D01"),
        stubFiles = mapOf(
            "src/Demo/Specs/CoreDefs.lean" to "namespace Demo.Specs.CoreDefs\ndef Target (n : Nat) : Prop := n = 0\ntheorem t0 : Target 0 := sorry\nend Demo.Specs.CoreDefs\n"
        ),
    )
    val okGenesis = validateSplitHelper(
        "demo", "GENESIS", CardKind.GENESIS,
        existingMainlinePaths = setOf("OVERVIEW.md", "src/Demo/Specs/Basic.lean"),
        req = genesisSpecReq,
    )
    assertTrue(okGenesis.children.size == 1 && okGenesis.children[0].kind == CardKind.SPEC, "GENESIS -> SPEC split must pass")

    val genesisProofReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("P1", "Proof 1", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/P1.lean"), "example : True := trivial")
        ),
        rewireParentDependsOn = listOf("P1"),
    )
    assertThrows<IllegalArgumentException>("GENESIS splitting into PROOF child must be rejected") {
        validateSplitHelper("demo", "GENESIS", CardKind.GENESIS, req = genesisProofReq)
    }

    val termSpecReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("D1", "Spec 1", CardKind.SPEC, 1, "", emptyList(), listOf("src/Demo/Specs/S1.lean"), "example : True := trivial")
        ),
        rewireParentDependsOn = listOf("D1"),
    )
    assertThrows<IllegalArgumentException>("TERMINAL splitting into SPEC child must be rejected") {
        validateSplitHelper("demo", "TERMINAL", CardKind.TERMINAL, req = termSpecReq)
    }

    val dupSpecReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("D1", "Spec 1", CardKind.SPEC, 1, "", emptyList(), listOf("src/Demo/Specs/Dup.lean"), "example : True := trivial"),
            SplitChildSpec("D2", "Spec 2", CardKind.SPEC, 1, "", listOf("D1"), listOf("src/Demo/Specs/Dup.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("D2"),
    )
    assertThrows<IllegalArgumentException>("Sequential SPEC children claiming duplicate src/Demo/Specs path must be rejected") {
        validateSplitHelper("demo", "GENESIS", CardKind.GENESIS, req = dupSpecReq)
    }

    val existingSpecReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("D1", "Spec 1", CardKind.SPEC, 1, "", emptyList(), listOf("src/Demo/Specs/Basic.lean"), "example : True := trivial")
        ),
        rewireParentDependsOn = listOf("D1"),
    )
    assertThrows<IllegalArgumentException>("SPEC child claiming existing mainline spec file must be rejected") {
        validateSplitHelper(
            "demo", "GENESIS", CardKind.GENESIS,
            existingMainlinePaths = setOf("OVERVIEW.md", "src/Demo/Specs/Basic.lean"),
            req = existingSpecReq,
        )
    }

    val reSplitReq = SplitCardRequest(
        children = listOf(
            SplitChildSpec("A3", "Retry Child 3", CardKind.PROOF, 10, "", emptyList(), listOf("src/Demo/Impl/A3.lean"), "example : True := trivial")
        ),
        rewireParentDependsOn = listOf("A3"),
    )
    val okReSplit = validateReSplitRetainsHistoryHelper(reSplitReq)
    assertTrue(
        okReSplit.rewireParentDependsOn == listOf("A1", "A2", "A3"),
        "Re-split must preserve parent's historical dependsOn [A1, A2] + [A3], got: ${okReSplit.rewireParentDependsOn}",
    )

    val explicitHistReq = reSplitReq.copy(rewireParentDependsOn = listOf("A1", "A2", "A3"))
    val okHist = validateReSplitRetainsHistoryHelper(explicitHistReq)
    assertTrue(okHist.rewireParentDependsOn == listOf("A1", "A2", "A3"), "Explicit historical deps must remain deduplicated in order")

    val unrelatedVoidedReq = reSplitReq.copy(rewireParentDependsOn = listOf("OTHER_ERR", "A3"))
    assertThrows<IllegalArgumentException>("Unrelated voided card in rewireParentDependsOn must still be rejected") {
        validateReSplitRetainsHistoryHelper(unrelatedVoidedReq)
    }

    println("[PASS] CardGraphValidator single-sink DAG, GENESIS->SPEC rules, cycles, path disjointness & sorry target checks")
}

private fun testRuntimeEnvHashAndLeanOnlyFilter() {
    val lakefileA = """
        name = "test1"
        version = "0.1.0"
        defaultTargets = ["Main"]

        [[lean_lib]]
        name = "Specs"
        srcDir = "src"

        [[lean_lib]]
        name = "Main"
        srcDir = "src"
    """.trimIndent()
    val lakefileB = """
        name = "completely_different_slug"
        version = "9.9.9"
        defaultTargets = ["CustomTarget"]

        [[lean_lib]]
        name = "OtherLib"
        srcDir = "alt_src"
    """.trimIndent()
    val manifestEmptyA = """{"version": "1.1.0", "packagesDir": ".lake/packages", "packages": [], "name": "test1", "lakeDir": ".lake"}"""

    val shaA = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", lakefileA, null)
    val shaB = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", lakefileB, manifestEmptyA)
    assertTrue(shaA == shaB, "Different project name/libs/empty manifest with same Lean toolchain must share runtimeEnvHash")

    val withReqA = lakefileA + "\n[[require]]\nname = \"mathlib\"\ngit = \"https://github.com/leanprover-community/mathlib4.git\"\nrev = \"v4.16.0\"\n"
    val withReqB = lakefileB + "\n[[require]]\nname = \"mathlib\"\ngit = \"https://github.com/leanprover-community/mathlib4.git\"\nrev = \"v4.16.0\"\n"
    val manifestPkgA = """{"name": "p1", "packages": [{"type": "git", "name": "mathlib", "rev": "abc123"}]}"""
    val manifestPkgB = """{"name": "p2", "packages": [{"rev": "abc123", "name": "mathlib", "type": "git"}]}"""
    val reqShaA = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", withReqA, manifestPkgA)
    val reqShaB = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", withReqB, manifestPkgB)
    assertTrue(reqShaA == reqShaB, "Same [[require]] and manifest packages with different project names must share runtimeEnvHash")

    assertTrue(shaA != reqShaA, "Adding external [[require]] / manifest packages must change runtimeEnvHash")
    val diffVer = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.17.0", lakefileA, null)
    assertTrue(shaA != diffVer, "Different leanToolchain must change runtimeEnvHash")

    val dummy = FileEntry("a".repeat(64), 10L)
    val fullFiles = linkedMapOf(
        "lean-toolchain" to dummy,
        "lakefile.toml" to dummy,
        "lake-manifest.json" to dummy,
        "src/Specs/Basic.lean" to dummy,
        "src/Impl/A.lean" to dummy,
        "test/Test/AxiomAudit.lean" to dummy,
        "docs/paper.pdf" to dummy,
        "docs/README.md" to dummy,
        "OVERVIEW.md" to dummy,
        "notes/C01.tex" to dummy,
        "project.toml" to dummy,
        "scratch/draft.lean" to dummy,
    )
    val filtered = SourceStore.filterLeanBuildFiles(fullFiles)
    val expectedKeys = setOf(
        "lean-toolchain", "lakefile.toml", "lake-manifest.json",
        "src/Specs/Basic.lean", "src/Impl/A.lean", "test/Test/AxiomAudit.lean",
    )
    assertTrue(filtered.keys == expectedKeys, "filterLeanBuildFiles mismatch: ${filtered.keys}")
    assertTrue(!SourceStore.isLeanBuildPath("docs/paper.pdf"), "docs/paper.pdf must not be a Lean build path")
    assertTrue(!SourceStore.isLeanBuildPath("notes/C01.tex"), "notes/C01.tex must not be a Lean build path")
    assertTrue(SourceStore.isLeanBuildPath("src/Targets/C01.lean"), "src/Targets/C01.lean must be a Lean build path")
    println("[PASS] SourceStore runtimeEnvHash canonicalization & Lean-only manifest filtering")
}

private fun testConfigLoaderSingleFileRoundTrip() {
    val tmp = Files.createTempDirectory("vl-unit-cfg")
    try {
        val centralFile = tmp.resolve("central.yaml").toFile()
        assertTrue(ConfigLoader.initCentral(centralFile), "first initCentral must generate central.yaml")
        assertTrue(centralFile.isFile, "central.yaml must exist")
        val generatedCentralText = Files.readString(centralFile.toPath(), StandardCharsets.UTF_8)
        assertTrue("configVersion: ${ConfigLoader.CURRENT_CONFIG_VERSION}" in generatedCentralText, "generated central.yaml must include current configVersion")
        assertTrue(!ConfigLoader.initCentral(centralFile), "second initCentral must reload existing file")
        assertTrue(ConfigLoader.central.configVersion == ConfigLoader.CURRENT_CONFIG_VERSION, "central configVersion must match CURRENT_CONFIG_VERSION")
        assertTrue(ConfigLoader.central.ktor.deployment.port == 8080, "default central port 8080")
        assertTrue(ConfigLoader.central.jwt.secret.isEmpty(), "default JWT secret must be empty string")
        assertTrue(ConfigLoader.central.system.workspaceTemplateDir == "data/workspaceTemplate", "default workspaceTemplateDir")
        assertTrue("data/workspaceTemplate" in generatedCentralText, "generated central.yaml must persist default workspaceTemplateDir")
        assertTrue(ConfigLoader.central.system.workspaceVersion == 1, "default workspaceVersion must be 1")
        assertTrue("workspaceVersion: 1" in generatedCentralText, "generated central.yaml must persist default workspaceVersion")

        val legacyCentralFile = tmp.resolve("central-legacy.yaml").toFile()
        Files.writeString(
            legacyCentralFile.toPath(),
            "ktor:\n  deployment:\n    port: 19090\njwt:\n  secret: \"keep-me\"\nobsoleteRemovedOption: true\n",
            StandardCharsets.UTF_8,
        )
        assertTrue(!ConfigLoader.initCentral(legacyCentralFile), "loading legacy central.yaml must return false")
        assertTrue(ConfigLoader.central.configVersion == ConfigLoader.CURRENT_CONFIG_VERSION, "legacy central config must upgrade")
        assertTrue(ConfigLoader.central.ktor.deployment.port == 19090, "legacy central custom port must be preserved")
        assertTrue(ConfigLoader.central.jwt.secret == "keep-me", "legacy central custom jwt secret must be preserved")
        val upgradedCentralText = Files.readString(legacyCentralFile.toPath(), StandardCharsets.UTF_8)
        assertTrue("configVersion: ${ConfigLoader.CURRENT_CONFIG_VERSION}" in upgradedCentralText, "rewritten central.yaml must persist upgraded configVersion")
        assertTrue("artifactCacheMaxBytes:" in upgradedCentralText, "rewritten central.yaml must backfill newly added fields")
        assertTrue("keep-me" in upgradedCentralText, "rewritten central.yaml must keep custom values")
        assertTrue("obsoleteRemovedOption" !in upgradedCentralText, "rewritten central.yaml must strip removed obsolete fields")

        val workerFile = tmp.resolve("worker.yaml").toFile()
        assertTrue(ConfigLoader.initWorker(workerFile), "first initWorker must generate worker.yaml")
        assertTrue(workerFile.isFile, "worker.yaml must exist")
        val generatedWorkerText = Files.readString(workerFile.toPath(), StandardCharsets.UTF_8)
        assertTrue("configVersion: ${ConfigLoader.CURRENT_CONFIG_VERSION}" in generatedWorkerText, "generated worker.yaml must include current configVersion")
        assertTrue(!ConfigLoader.initWorker(workerFile), "second initWorker must reload existing file")
        assertTrue(ConfigLoader.worker.configVersion == ConfigLoader.CURRENT_CONFIG_VERSION, "worker configVersion must match")
        assertTrue(ConfigLoader.worker.worker.token.isEmpty(), "default worker token must be empty")

        val legacyWorkerFile = tmp.resolve("worker-legacy.yaml").toFile()
        Files.writeString(
            legacyWorkerFile.toPath(),
            "configVersion: 13\nworker:\n  token: \"vlw_keep_me_token\"\n  userUuid: \"old-uuid\"\n  nodeName: \"my-mac-node\"\ncapacity:\n  hardwareMaxSlots: 16\nremovedWorkerFlag: 42\n",
            StandardCharsets.UTF_8,
        )
        assertTrue(!ConfigLoader.initWorker(legacyWorkerFile), "loading legacy worker.yaml must return false")
        assertTrue(ConfigLoader.worker.configVersion == ConfigLoader.CURRENT_CONFIG_VERSION, "legacy worker config must upgrade")
        assertTrue(ConfigLoader.worker.worker.token == "vlw_keep_me_token", "legacy worker token must be preserved")
        val upgradedWorkerText = Files.readString(legacyWorkerFile.toPath(), StandardCharsets.UTF_8)
        assertTrue("configVersion: ${ConfigLoader.CURRENT_CONFIG_VERSION}" in upgradedWorkerText, "rewritten worker.yaml must persist upgraded configVersion")
        assertTrue("packageDownloadTimeoutSeconds:" in upgradedWorkerText, "rewritten worker.yaml must backfill newly added fields")
        assertTrue("vlw_keep_me_token" in upgradedWorkerText, "rewritten worker.yaml must keep token")
        assertTrue(
            "removedWorkerFlag" !in upgradedWorkerText && "capacity:" !in upgradedWorkerText &&
                "userUuid:" !in upgradedWorkerText && "nodeName:" !in upgradedWorkerText,
            "rewritten worker.yaml must strip obsolete capacity, userUuid, nodeName, and removed fields",
        )
        assertTrue("capacity:" !in upgradedCentralText, "rewritten central.yaml must strip obsolete capacity section")

        WorkerCapacityConfig().validate()
        assertTrue(runCatching { WorkerCapacityConfig(memoryFraction = 0.0).validate() }.isFailure, "memoryFraction=0 must fail validate()")
        assertTrue(runCatching { WorkerCapacityConfig(memoryFraction = 1.5).validate() }.isFailure, "memoryFraction>1 must fail validate()")
        assertTrue(runCatching { WorkerCapacityConfig(maxJobSeconds = 0).validate() }.isFailure, "maxJobSeconds<1 must fail validate()")
        assertTrue(runCatching { WorkerCapacityConfig(blobCacheMaxBytes = -1).validate() }.isFailure, "negative cache bytes must fail validate()")

        val markerComment = "# keep-untouched-when-current\n"
        Files.writeString(legacyWorkerFile.toPath(), markerComment + upgradedWorkerText, StandardCharsets.UTF_8)
        assertTrue(!ConfigLoader.initWorker(legacyWorkerFile), "reloading current worker.yaml must return false")
        val afterCurrentReload = Files.readString(legacyWorkerFile.toPath(), StandardCharsets.UTF_8)
        assertTrue(afterCurrentReload.startsWith(markerComment), "current-version config must not be rewritten unnecessarily")

        ConfigLoader.initCentral(centralFile)
    } finally {
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }
    println("[PASS] ConfigLoader single-file central.yaml / worker.yaml round-trip & configVersion auto-upgrade")
}

private fun testBuildSeedCacheCompatAndConcurrentRefcount() {
    val tmp = Files.createTempDirectory("vl-unit-seed")
    try {
        val cache = BuildSeedCache(tmp.resolve("cache").toFile())
        val m1 = mapOf(
            "lean-toolchain" to FileEntry("1".repeat(64), 20L),
            "lakefile.toml" to FileEntry("2".repeat(64), 100L),
            "lake-manifest.json" to FileEntry("3".repeat(64), 50L),
            "src/Impl/Keep.lean" to FileEntry("4".repeat(64), 30L),
        )
        val m1ImplChanged = m1 + ("src/Impl/Keep.lean" to FileEntry("9".repeat(64), 30L))
        val m2 = mapOf(
            "lean-toolchain" to FileEntry("5".repeat(64), 20L),
            "lakefile.toml" to FileEntry("2".repeat(64), 100L),
        )

        val k1 = cache.compatibilityKey(m1, "envA")
        val k1b = cache.compatibilityKey(m1ImplChanged, "envA")
        val k2 = cache.compatibilityKey(m2, "envA")
        val kEnvB = cache.compatibilityKey(m1, "envB")
        assertTrue(k1 == k1b, "changing src/Impl/* must not change build seed compatibilityKey")
        assertTrue(k1 != k2, "changing lean-toolchain must change compatibilityKey")
        assertTrue(k1 != kEnvB, "changing runtimeEnvHash must change compatibilityKey")

        val wsSrc = tmp.resolve("ws-src").toFile()
        val libImpl = File(wsSrc, ".lake/build/lib/Demo/Impl").apply { assertTrue(mkdirs(), "mkdir libImpl") }
        val libLeanImpl = File(wsSrc, ".lake/build/lib/lean/Demo/Impl").apply { assertTrue(mkdirs(), "mkdir libLeanImpl") }
        File(libImpl, "Keep.olean").writeText("keep-olean-payload")
        File(libImpl, "Old.olean").writeText("old-olean-payload")
        File(libLeanImpl, "Keep.olean").writeText("keep-lean416-payload")
        File(libLeanImpl, "Old.olean").writeText("old-lean416-payload")

        val inputs = mapOf("src/Demo/Impl/Keep.lean" to "4".repeat(64))
        cache.saveSeed(wsSrc, false, k1, inputs)

        val wsDst = tmp.resolve("ws-dst").toFile().apply { assertTrue(mkdirs(), "mkdir wsDst") }
        assertTrue(cache.restoreSeed(wsDst, k1, inputs, "Demo").restored, "restoreSeed should hit saved seed")
        assertTrue(File(wsDst, ".lake/build/lib/Demo/Impl/Keep.olean").isFile, "Keep.olean must be restored")
        assertTrue(!File(wsDst, ".lake/build/lib/Demo/Impl/Old.olean").exists(), "stale Old.olean must be pruned on restore")
        assertTrue(File(wsDst, ".lake/build/lib/lean/Demo/Impl/Keep.olean").isFile, "Lean 4.16 Keep.olean must be restored")
        assertTrue(!File(wsDst, ".lake/build/lib/lean/Demo/Impl/Old.olean").exists(), "stale Lean 4.16 Old.olean must be pruned on restore")

        val fallbackCache = BuildSeedCache(tmp.resolve("cache-fallback").toFile())
        fallbackCache.saveSeed(wsSrc, true, k1, inputs)
        val wsFallback = tmp.resolve("ws-fallback").toFile().apply { assertTrue(mkdirs(), "mkdir wsFallback") }
        assertTrue(fallbackCache.restoreSeed(wsFallback, k1, inputs, "Demo").restored, "restoreSeed must fall back to verified seed")
        assertTrue(File(wsFallback, ".lake/build/lib/lean/Demo/Impl/Keep.olean").isFile, "fallback verified Keep.olean must be restored")

        // Concurrent restore + save/prune stress test
        val pool = Executors.newFixedThreadPool(6)
        val err = AtomicReference<Throwable>(null)
        val futures = mutableListOf<Future<*>>()
        for (tid in 0 until 4) {
            futures += pool.submit {
                try {
                    for (iter in 0 until 6) {
                        val wd = tmp.resolve("conc-r-$tid-$iter").toFile().apply { mkdirs() }
                        assertTrue(cache.restoreSeed(wd, k1, inputs, "Demo").restored, "concurrent restoreSeed must succeed")
                        val content = File(wd, ".lake/build/lib/Demo/Impl/Keep.olean").readText()
                        assertTrue(content == "keep-olean-payload", "restored Keep.olean payload corrupted")
                    }
                } catch (ex: Throwable) {
                    err.compareAndSet(null, ex)
                }
            }
        }
        for (wid in 0 until 2) {
            futures += pool.submit {
                try {
                    for (iter in 0 until 5) {
                        val iterHash = "%064x".format(wid * 100 + iter + 10)
                        cache.saveSeed(wsSrc, false, k1, mapOf("src/Demo/Impl/Keep.lean" to iterHash))
                    }
                } catch (ex: Throwable) {
                    err.compareAndSet(null, ex)
                }
            }
        }
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdownNow()
        err.get()?.let { throw AssertionError("Concurrent BuildSeedCache failure", it) }

        // 1. filterBuiltInputs excludes uncompiled src/*.lean & non-src files; empty (0-.olean) build is never cached
        val wsEmpty = tmp.resolve("ws-empty").toFile()
        assertTrue(File(wsEmpty, ".lake/build/lib/Impl").mkdirs(), "mkdir wsEmpty lib")
        val allThreeInputs = mapOf(
            "lean-toolchain" to "1".repeat(64),
            "test/Test/AxiomAudit.lean" to "2".repeat(64),
            "scratch/Probe.lean" to "3".repeat(64),
            "src/Impl/A.lean" to "a".repeat(64),
            "src/Impl/B.lean" to "b".repeat(64),
            "src/Impl/C.lean" to "c".repeat(64),
        )
        assertTrue(BuildSeedCache.filterBuiltInputs(File(wsEmpty, ".lake/build"), allThreeInputs).isEmpty(), "0-.olean build must produce empty filtered inputs")
        val smartCache = BuildSeedCache(tmp.resolve("cache-smart").toFile())
        smartCache.saveSeed(wsEmpty, false, k1, allThreeInputs)
        val wsEmptyDst = tmp.resolve("ws-empty-dst").toFile().apply { assertTrue(mkdirs(), "mkdir wsEmptyDst") }
        assertTrue(!smartCache.restoreSeed(wsEmptyDst, k1, allThreeInputs).restored, "0-.olean build must NOT be saved or restored")

        // 2. Cross-pool best-score selection: full 3-module verified seed beats newer partial 1-module diagnostic seed
        val wsFull = tmp.resolve("ws-full").toFile()
        val fullLib = File(wsFull, ".lake/build/lib/Impl").apply { assertTrue(mkdirs(), "mkdir fullLib") }
        File(fullLib, "A.olean").writeText("full-A")
        File(fullLib, "B.olean").writeText("full-B")
        File(fullLib, "C.olean").writeText("full-C")
        smartCache.saveSeed(wsFull, true, k1, allThreeInputs)

        val wsPartial = tmp.resolve("ws-partial").toFile()
        val partialLib = File(wsPartial, ".lake/build/lib/Impl").apply { assertTrue(mkdirs(), "mkdir partialLib") }
        File(partialLib, "A.olean").writeText("partial-A")
        smartCache.saveSeed(wsPartial, false, k1, allThreeInputs)

        val wsCrossDst = tmp.resolve("ws-cross-dst").toFile().apply { assertTrue(mkdirs(), "mkdir wsCrossDst") }
        val crossRes = smartCache.restoreSeed(wsCrossDst, k1, allThreeInputs)
        assertTrue(crossRes.restored, "cross-pool restore must succeed")
        assertTrue(crossRes.pool == "verified", "full verified seed must beat newer partial diag seed, got=${crossRes.pool}")
        assertTrue(crossRes.matchedModules == 3 && crossRes.seedModules == 3, "expected 3/3 matched modules, got=${crossRes.matchedModules}/${crossRes.seedModules}")
        assertTrue(File(wsCrossDst, ".lake/build/lib/Impl/B.olean").isFile, "B.olean from verified seed must be restored")
        assertTrue(File(wsCrossDst, ".lake/build/lib/Impl/C.olean").isFile, "C.olean from verified seed must be restored")

        // 3. Corrupt/mismatched meta.json strict integrity rejection
        val corruptCache = BuildSeedCache(tmp.resolve("cache-corrupt").toFile())
        corruptCache.saveSeed(wsPartial, false, k1, allThreeInputs)
        val corruptDiagRoot = tmp.resolve("cache-corrupt/diagnostic").toFile()
        val corruptDirs = corruptDiagRoot.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
        assertTrue(corruptDirs != null && corruptDirs.size == 1, "expected 1 diagnostic seed dir")
        val forgedMeta = """{"compatibilityKey":"$k1","inputs":{"src/Impl/A.lean":"${"a".repeat(64)}","src/Impl/B.lean":"${"b".repeat(64)}"},"bytes":128,"savedAtMs":999999}"""
        File(corruptDirs!![0], "meta.json").writeText(forgedMeta)

        val reloadedCorruptCache = BuildSeedCache(tmp.resolve("cache-corrupt").toFile())
        val wsCorruptDst = tmp.resolve("ws-corrupt-dst").toFile().apply { assertTrue(mkdirs(), "mkdir wsCorruptDst") }
        val corruptRes = reloadedCorruptCache.restoreSeed(wsCorruptDst, k1, allThreeInputs)
        assertTrue(!corruptRes.restored, "mismatched meta.json referencing missing .olean must be rejected cleanly")

        // 4. Per-slotKey dedupe + byte-budget true LRU eviction (verified=1/project, diagnostic=1/session)
        val evictCache = BuildSeedCache(tmp.resolve("cache-evict").toFile())
        fun mkTinyWs(tag: String): Pair<File, Map<String, String>> {
            val ws = tmp.resolve("ws-tiny-$tag").toFile()
            File(ws, ".lake/build/lib/Impl").apply { mkdirs() }.let { File(it, "$tag.olean").writeText("x".repeat(200)) }
            return ws to mapOf("src/Impl/$tag.lean" to "%064x".format(tag.hashCode().toLong() and 0xffffffffL))
        }
        val prevCap = dev.voirilyn.voirilean.config.capacityConfig
        try {
            dev.voirilyn.voirilean.config.ConfigLoader.applyWorkerCapacity(prevCap.copy(diagnosticCacheMaxBytes = 450L, verifiedSeedMaxBytes = 450L))
            val (wsA1, inA1) = mkTinyWs("A1"); val (wsA2, inA2) = mkTinyWs("A2")
            val (wsB, inB) = mkTinyWs("B"); val (wsC, inC) = mkTinyWs("C")
            evictCache.saveSeed(wsA1, false, k1, inA1, "$k1:sessA"); Thread.sleep(10)
            evictCache.saveSeed(wsA2, false, k1, inA2, "$k1:sessA"); Thread.sleep(10)
            evictCache.saveSeed(wsB, false, k1, inB, "$k1:sessB"); Thread.sleep(10)
            assertTrue(evictCache.restoreSeed(tmp.resolve("ws-hit-a").toFile().apply { mkdirs() }, k1, inA2).matchedModules == 1, "sessA must hit")
            Thread.sleep(10); evictCache.saveSeed(wsC, false, k1, inC, "$k1:sessC")
            assertTrue(tmp.resolve("cache-evict/diagnostic").toFile().listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.size == 2, "must keep 2 sessions (A+C)")
            assertTrue(evictCache.restoreSeed(tmp.resolve("ws-chk-a").toFile().apply { mkdirs() }, k1, inA2).matchedModules == 1, "active sessA survives LRU")
            assertTrue(evictCache.restoreSeed(tmp.resolve("ws-chk-b").toFile().apply { mkdirs() }, k1, inB).matchedModules == 0, "untouched sessB evicted by LRU")
            evictCache.saveSeed(wsA1, true, k1, inA1); Thread.sleep(10)
            evictCache.saveSeed(wsA2, true, k1, inA2); Thread.sleep(10)
            evictCache.saveSeed(wsB, true, k2, inB)
            assertTrue(tmp.resolve("cache-evict/verified").toFile().listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.size == 2, "verified keeps 1/project (k1+k2)")
        } finally { dev.voirilyn.voirilean.config.ConfigLoader.applyWorkerCapacity(prevCap) }
    } finally {
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }
    println("[PASS] BuildSeedCache compatibilityKey, stale pruning, cross-pool scoring, LRU eviction & concurrent safety")
}

private fun testMathlibLakefileAndToolchainHelpers() {
    val mathlibDep = ExternalLakeDependency(
        name = "mathlib",
        git = "https://github.com/leanprover-community/mathlib4.git",
        rev = "v4.16.0",
    )
    val mathlibToml = LeanImportsGenerator.defaultLakefileToml(
        projectId = ProjectId("huang-sensitivity"),
        moduleRoot = "HuangSensitivity",
        externalDeps = listOf(mathlibDep),
    )
    assertTrue("""name = "mathlib"""" in mathlibToml, "mathlib defaultLakefileToml must include mathlib require")
    assertTrue("""rev = "v4.16.0"""" in mathlibToml, "mathlib defaultLakefileToml must include rev tag")
    assertTrue("[leanOptions]" in mathlibToml && "autoImplicit = false" in mathlibToml && "allowNonModules = true" in mathlibToml && "relaxedAutoImplicit" !in mathlibToml, "defaultLakefileToml must include allowNonModules and autoImplicit = false")

    val sortedDeps = LeanImportsGenerator.validateExternalDependencies(
        listOf(
            ExternalLakeDependency("mathlib", " https://github.com/leanprover-community/mathlib4.git ", " v4.16.0 "),
            ExternalLakeDependency("aesop", "https://github.com/leanprover-community/aesop.git", "v4.16.0", "sub/pkg"),
        ),
        lakePkgName = "demo",
    )
    assertTrue(sortedDeps.map { it.name } == listOf("aesop", "mathlib"), "validateExternalDependencies must sort deterministically")
    assertTrue(sortedDeps[0].subDir == "sub/pkg", "validateExternalDependencies must preserve normalized subDir")
    val withSubDirToml = LeanImportsGenerator.defaultLakefileToml(ProjectId("demo"), "Demo", externalDeps = sortedDeps)
    assertTrue("""subDir = "sub/pkg"""" in withSubDirToml, "defaultLakefileToml must emit subDir when present")

    val badDepCases = listOf(
        listOf(ExternalLakeDependency("evil", "file:///etc/passwd", "main")),
        listOf(ExternalLakeDependency("evil", "http://example.com/repo.git", "main")),
        listOf(ExternalLakeDependency("evil", "/local/path", "main")),
        listOf(ExternalLakeDependency("Targets", "https://github.com/org/repo.git", "main")),
        listOf(ExternalLakeDependency("demo", "https://github.com/org/repo.git", "main")),
        listOf(ExternalLakeDependency("bad name", "https://github.com/org/repo.git", "main")),
        listOf(ExternalLakeDependency("pkg", "https://github.com/org/repo.git", "--upload-pack=evil")),
        listOf(ExternalLakeDependency("pkg", "https://github.com/org/repo.git", "v1..v2")),
        listOf(ExternalLakeDependency("pkg", "https://github.com/org/repo.git", "main", "../escape")),
        listOf(
            ExternalLakeDependency("aesop", "https://github.com/leanprover-community/aesop.git", "v4.16.0"),
            ExternalLakeDependency("Aesop", "https://github.com/leanprover-community/aesop.git", "v4.16.0"),
        ),
    )
    for (badCase in badDepCases) {
        var threw = false
        try {
            LeanImportsGenerator.validateExternalDependencies(badCase, lakePkgName = "demo")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw, "validateExternalDependencies must reject invalid input: $badCase")
    }

    val plainToml = LeanImportsGenerator.defaultLakefileToml(ProjectId("plain"))
    assertTrue(!ToolchainManager.hasExternalPackages(plainToml, null), "plain lakefile has no external packages")
    assertTrue(!ToolchainManager.requiresMathlibCache(plainToml, null), "plain lakefile does not require mathlib cache")

    val commentedMathlibToml = plainToml + "\n# [[require]]\n# name = \"mathlib\"\n"
    assertTrue(!ToolchainManager.hasExternalPackages(commentedMathlibToml, null), "commented require must be ignored")
    assertTrue(!ToolchainManager.requiresMathlibCache(commentedMathlibToml, null), "commented mathlib must be ignored")

    val batteriesToml = plainToml + "\n[[require]]\nname = \"batteries\"\ngit = \"https://github.com/leanprover-community/batteries\"\n"
    assertTrue(ToolchainManager.hasExternalPackages(batteriesToml, null), "batteries require must count as external package")
    assertTrue(!ToolchainManager.requiresMathlibCache(batteriesToml, null), "batteries alone must not trigger mathlib cache")

    assertTrue(ToolchainManager.hasExternalPackages(mathlibToml, null), "mathlib require must count as external package")
    assertTrue(ToolchainManager.requiresMathlibCache(mathlibToml, null), "mathlib require must trigger mathlib cache")

    val mathlibManifest = """{"version": "1.1.0", "packages": [{"name": "mathlib", "type": "git"}]}"""
    assertTrue(ToolchainManager.requiresMathlibCache(plainToml, mathlibManifest), "mathlib in manifest must trigger cache")

    val tmpRoot = Files.createTempDirectory("vl-unit-pkg").toFile()
    try {
        val pkgsRoot = File(tmpRoot, "packages")
        val lockDir = File(pkgsRoot, "lock123")
        assertTrue(File(lockDir, ".lake/packages/mathlib").mkdirs(), "mkdir cachedPkg")
        File(lockDir, "lake-manifest.json").writeText("{\"from\":\"lock\"}\n")

        val wsEmpty = File(tmpRoot, "ws-empty").apply { assertTrue(mkdirs(), "mkdir wsEmpty") }
        ToolchainManager.linkOrCopyPackagesFromRoot(pkgsRoot, "lock123", wsEmpty)
        val copiedManifest = File(wsEmpty, "lake-manifest.json")
        assertTrue(copiedManifest.isFile, "fallback lake-manifest.json must be copied when absent")
        assertTrue("\"from\":\"lock\"" in copiedManifest.readText(), "copied manifest content check")
        assertTrue(File(wsEmpty, ".lake/packages/mathlib").exists(), "mathlib package dir linked/copied")

        val wsPreset = File(tmpRoot, "ws-preset").apply { assertTrue(mkdirs(), "mkdir wsPreset") }
        val existingManifest = File(wsPreset, "lake-manifest.json").apply { writeText("{\"from\":\"project\"}\n") }
        ToolchainManager.linkOrCopyPackagesFromRoot(pkgsRoot, "lock123", wsPreset)
        assertTrue("\"from\":\"project\"" in existingManifest.readText(), "existing lake-manifest.json must not be overwritten")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot)
    }
    println("[PASS] LeanImportsGenerator & ToolchainManager Mathlib/manifest helpers")
}

private fun testLeanSourceIndexerCache() {
    val lru = LruCache<String, Int>(maxEntries = 2)
    lru["a"] = 1
    lru["b"] = 2
    assertTrue(lru["a"] == 1, "LRU access refreshes 'a'")
    lru["c"] = 3
    assertTrue(lru["b"] == null && lru["a"] == 1 && lru["c"] == 3, "LRU must evict least-recently-used key 'b'")

    val indexer = LeanSourceIndexer()
    var calls = 0
    val first = indexer.indexLeanCached("src/Impl/Demo.lean", "sha_a") {
        calls++
        "namespace Demo\ntheorem ok : 1 + 1 = 2 := by omega\nend Demo\n"
    }
    val hit = indexer.indexLeanCached("src/Impl/Demo.lean", "sha_a") {
        calls++
        throw AssertionError("Cache hit must not invoke sourceProvider")
    }
    assertTrue(calls == 1, "indexLeanCached must invoke provider once on cache hit")
    assertTrue(first.declarations.size == 1 && hit.declarations.size == 1, "cached declarations preserved")

    indexer.indexLeanCached("src/Impl/Demo.lean", "sha_b") {
        calls++
        "namespace Demo\ntheorem ok2 : True := trivial\nend Demo\n"
    }
    assertTrue(calls == 2, "different sha256 must recompute")

    val attrMod = indexer.indexLean("src/Impl/AttrWhere.lean", "@[default_instance]\ndef foo_where (n : Nat) : Nat := n + 1\n")
    assertTrue(attrMod.declarations.size == 1, "attributed def with _where must index 1 declaration")
    val sig = attrMod.declarations[0].signature
    assertTrue("def foo_where (n : Nat) : Nat" in sig, "attributed def signature must not truncate on attribute keyword or _where: $sig")
    println("[PASS] LruCache & LeanSourceIndexer cache by (path, sha256) & attribute/where signature parsing")
}

private fun testTelemetryStoreDownsampling() {
    val from = 1000L
    val raw = listOf(
        MonitorPoint(900L, 99.0, 99.0, 99.0, 9999.0, 8888.0),
        MonitorPoint(1000L, 10.0, 20.0, 30.0, 1000.0, 400.0),
        MonitorPoint(1015L, 30.0, 40.0, 50.0, 3000.0, 800.0),
        MonitorPoint(1030L, 50.0, 60.0, 70.0, 5000.0, 1200.0),
    )
    val downsampled = TelemetryStore.downsampleHistory(raw, from, 30L)
    assertTrue(downsampled.size == 2, "expected 2 buckets of 30s, got ${downsampled.size}")
    assertTrue(abs(downsampled[0].cpu!! - 20.0) < 1e-6, "bucket 0 CPU mean should be 20.0")
    assertTrue(abs(downsampled[0].memory!! - 30.0) < 1e-6, "bucket 0 Memory mean should be 30.0")
    assertTrue(abs(downsampled[0].disk!! - 40.0) < 1e-6, "bucket 0 Disk mean should be 40.0")
    assertTrue(abs(downsampled[0].rx!! - 2000.0) < 1e-6, "bucket 0 RX mean should be 2000.0")
    assertTrue(abs(downsampled[0].tx!! - 600.0) < 1e-6, "bucket 0 TX mean should be 600.0")
    assertTrue(abs(downsampled[1].cpu!! - 50.0) < 1e-6, "bucket 1 CPU should be 50.0")
    assertTrue(abs(downsampled[1].rx!! - 5000.0) < 1e-6, "bucket 1 RX should be 5000.0")

    val tmpDir = Files.createTempDirectory("vl-unit-telemetry").toFile()
    try {
        val nowSec = Clock.System.now().epochSeconds
        val nodeId = WorkerNodeId("33333333-2222-3333-4444-555555555555")
        val nodeRec = sampleWorkerNode(nodeId, nodeName = "central", isBuiltinCentral = true)
        val telemetryFile = File(tmpDir, "telemetry.json.gz")
        val writer = TelemetryStore(telemetryFile)
        val m1 = WorkerFrame.TelemetryMetrics(25.0, 4L shl 30, 16L shl 30, 20L shl 30, 80L shl 30, 100L shl 30, 1000.0, 500.0, 15_000L, 7_500L)
        val m2 = m1.copy(cpuPercent = 45.0, netRxDeltaBytes = 20_000L, netTxDeltaBytes = 2_500L)
        writer.recordWorkerHeartbeat(nodeId, m1, timestampSec = nowSec - 5L * 86400L)
        writer.recordWorkerHeartbeat(nodeId, m1, timestampSec = nowSec - 90L)
        writer.recordWorkerHeartbeat(nodeId, m2, timestampSec = nowSec - 30L)
        writer.stopAndFlush()
        assertTrue(telemetryFile.isFile && telemetryFile.length() > 0L, "telemetry.json.gz must be written")

        val reloaded = TelemetryStore(telemetryFile).apply { loadFromDisk(nowSec) }
        val restoredNode = reloaded.buildMonitorSnapshot("1h", WorkerRegistry(), MonitorWorkloadBundle(listOf(nodeRec), emptyMap(), emptyMap(), 0, 0), null).nodes.single()
        assertTrue(restoredNode.history.size == 2, "expected 2 restored samples after pruning 5d-old point, got ${restoredNode.history.size}")
        assertTrue(restoredNode.networkTotals?.rxBytes == 35_000L && restoredNode.networkTotals.txBytes == 10_000L, "networkTotals mismatch: ${restoredNode.networkTotals}")

        reloaded.removeNode(nodeId)
        reloaded.stopAndFlush()
        assertTrue(!telemetryFile.exists(), "removing last node and flushing must delete telemetry.json.gz")

        telemetryFile.writeText("not-gzip-data")
        TelemetryStore(telemetryFile).loadFromDisk(nowSec)
        assertTrue(!telemetryFile.exists(), "corrupt telemetry.json.gz must be removed on load")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpDir)
    }
    println("[PASS] TelemetryStore downsampleHistory & single-file Gzip disk persistence round-trip")
}

private fun testSourceChecksPrimeIdentifier() {
    val primeBypassAttempt = "let x' := 1\ntheorem bad : True := sorry\n"
    val res = SourceChecks.scanTexts(mapOf("src/Impl/Prime.lean" to primeBypassAttempt), listOf("sorry", "admit", "axiom"))
    assertTrue(!res.passed, "prime identifier x' must not mask subsequent sorry")
    assertTrue(res.violations.size == 1 && res.violations[0].line == 2, "expected sorry violation at line 2, got ${res.violations}")

    val validChars = "def a := 'a'\ndef q := '\\''\ndef ok : Nat := 1\n"
    val okRes = SourceChecks.scanTexts(mapOf("src/Impl/Chars.lean" to validChars), listOf("sorry", "admit", "axiom"))
    assertTrue(okRes.passed, "valid char literals must pass cleanly")

    val primedAxiom = "def axiom' : Nat := 1\ntheorem leak : True := sorry\n"
    val primedRes = SourceChecks.scanTexts(mapOf("src/Impl/PrimedAxiom.lean" to primedAxiom), listOf("sorry", "admit", "axiom"))
    assertTrue(!primedRes.passed, "primed identifier axiom' must not hide following sorry")
    assertTrue(primedRes.violations.any { it.token == "sorry" && it.line == 2 }, "expected sorry violation at line 2 after axiom', got ${primedRes.violations}")

    val interpBad = "def msg : String := s!\"literal sorry {sorry}\"\n"
    val interpBadRes = SourceChecks.scanTexts(mapOf("src/Impl/InterpBad.lean" to interpBad), listOf("sorry"))
    assertTrue(!interpBadRes.passed && interpBadRes.violations.size == 1, "sorry inside s!\"{sorry}\" interpolation must be caught")

    val interpOk = "def msg : String := s!\"sorry {1 + 1}\"\n"
    val interpOkRes = SourceChecks.scanTexts(mapOf("src/Impl/InterpOk.lean" to interpOk), listOf("sorry"))
    assertTrue(interpOkRes.passed, "sorry in plain text part of s!\"sorry {1 + 1}\" must be masked")
    println("[PASS] SourceChecks prime-identifier, interpolated string & char literal handling")
}

private fun testDeleteRecursivelySafeSymlink() {
    val root = Files.createTempDirectory("vl-unit-symlink")
    try {
        val externalDir = Files.createDirectories(root.resolve("external"))
        val keepFile = externalDir.resolve("keep.txt")
        Files.writeString(keepFile, "must survive", StandardCharsets.UTF_8)

        val targetDir = Files.createDirectories(root.resolve("target"))
        Files.writeString(targetDir.resolve("local.txt"), "delete me", StandardCharsets.UTF_8)
        Files.createSymbolicLink(targetDir.resolve("link"), externalDir)
        Files.createSymbolicLink(targetDir.resolve("dangling"), root.resolve("nonexistent-target"))

        FileUtils.deleteRecursivelySafe(targetDir.toFile())
        assertTrue(!Files.exists(targetDir) && !Files.isSymbolicLink(targetDir), "target directory must be deleted")
        assertTrue(Files.isRegularFile(keepFile), "symlinked external file must NOT be deleted")

        // FileUtils.copyDirectory: CoW clone write isolation, empty & non-empty existing target, no symlink dereference
        val src = Files.createDirectories(root.resolve("src-tree"))
        Files.createDirectories(src.resolve("sub/empty"))
        Files.writeString(src.resolve("a.txt"), "orig-a", StandardCharsets.UTF_8)
        Files.writeString(src.resolve("sub/b.bin"), "orig-b", StandardCharsets.UTF_8)
        Files.createSymbolicLink(src.resolve("ext-link"), externalDir)

        val dstFresh = root.resolve("dst-fresh").toFile()
        FileUtils.copyDirectory(src.toFile(), dstFresh)
        assertTrue(File(dstFresh, "a.txt").readText() == "orig-a" && File(dstFresh, "sub/b.bin").readText() == "orig-b", "fresh copy contents")
        assertTrue(File(dstFresh, "sub/empty").isDirectory && !File(dstFresh, "src-tree").exists(), "fresh copy structure without nesting")
        File(dstFresh, "a.txt").writeText("mutated-a")
        assertTrue(Files.readString(src.resolve("a.txt")) == "orig-a", "CoW clone write must NOT mutate source")

        val dstEmpty = Files.createDirectories(root.resolve("dst-empty")).toFile()
        FileUtils.copyDirectory(src.toFile(), dstEmpty)
        assertTrue(File(dstEmpty, "a.txt").readText() == "orig-a" && !File(dstEmpty, "src-tree").exists(), "empty existing target must not nest")

        val dstNonEmpty = Files.createDirectories(root.resolve("dst-nonempty")).toFile()
        File(dstNonEmpty, "preexisting.txt").writeText("keep")
        FileUtils.copyDirectory(src.toFile(), dstNonEmpty)
        assertTrue(File(dstNonEmpty, "preexisting.txt").readText() == "keep" && File(dstNonEmpty, "a.txt").readText() == "orig-a" && !File(dstNonEmpty, "src-tree").exists(), "non-empty target merges without nesting")
        FileUtils.deleteRecursivelySafe(dstFresh)
        assertTrue(Files.readString(keepFile) == "must survive", "deleting cloned dir must not touch symlinked external file")
    } finally {
        FileUtils.deleteRecursivelySafe(root.toFile())
    }
    println("[PASS] FileUtils.deleteRecursivelySafe & CoW copyDirectory handle symlinks and write isolation safely")
}

private fun testCardGraphValidatorDirectoryOverlap() {
    assertTrue(CardGraphValidator.pathsOverlap(listOf("src/Impl/Foo"), listOf("src/Impl/Foo/Bar.lean")), "directory prefix without trailing slash must overlap child path")
    assertTrue(CardGraphValidator.pathsOverlap(listOf("src/Impl/Foo/Bar.lean"), listOf("src/Impl/Foo")), "child path must overlap directory prefix without trailing slash")
    assertTrue(!CardGraphValidator.pathsOverlap(listOf("src/Impl/Foo"), listOf("src/Impl/FooBar.lean")), "sibling prefix Foo vs FooBar.lean must not overlap")
    println("[PASS] CardGraphValidator.pathsOverlap handles directory prefixes safely")
}

private fun testBlobCacheVerifiedPut() {
    val blobsDir = Files.createTempDirectory("vl-unit-blobs")
    try {
        val cache = BlobCache(blobsDir.toFile(), null)
        val full = "Hello Voirilean Verified HTTP Blob Pull!".toByteArray(StandardCharsets.UTF_8)
        val shaHex = FileUtils.sha256Hex(full)

        assertTrue(!cache.hasBlob(shaHex), "blob must not exist before putVerified")
        cache.putVerified(shaHex, full)
        cache.putVerified(shaHex, full)
        assertTrue(cache.hasBlob(shaHex), "blob must exist after putVerified")
        assertTrue(full.contentEquals(cache.readBlob(shaHex)), "stored blob bytes mismatch")

        assertThrows<IllegalArgumentException>("SHA-256 mismatch must throw IllegalArgumentException") {
            cache.putVerified(shaHex, "tampered bytes".toByteArray(StandardCharsets.UTF_8))
        }
        assertThrows<IllegalArgumentException>("invalid SHA-256 must throw IllegalArgumentException") {
            cache.putVerified("not-a-valid-sha", full)
        }
    } finally {
        FileUtils.deleteRecursivelySafe(blobsDir.toFile())
    }
    println("[PASS] BlobCache putVerified round-trip & SHA-256 integrity guard")
}

private fun testJobLogStoreUtf8Alignment() {
    val text = "你好世界🚀\n"
    val all = text.toByteArray(StandardCharsets.UTF_8)
    val reconstructed = StringBuilder()
    var off = 0
    val limit = 5
    while (off < all.size) {
        val len = minOf(limit, all.size - off)
        val slice = all.copyOfRange(off, off + len)
        val hasMore = (off + len) < all.size
        val (start, end) = JobLogStore.alignUtf8Bounds(slice, off == 0, hasMore)
        assertTrue(end > start, "chunk must advance at least one full UTF-8 character with limit=5")
        val chunk = String(slice, start, end - start, StandardCharsets.UTF_8)
        assertTrue("\uFFFD" !in chunk, "UTF-8 chunk must not contain replacement char: $chunk")
        reconstructed.append(chunk)
        off += end
    }
    assertTrue(text == reconstructed.toString(), "reconstructed UTF-8 text mismatch: $reconstructed")

    val midTail = all.copyOfRange(1, all.size)
    val (tailStart, tailEnd) = JobLogStore.alignUtf8Bounds(midTail, false, false)
    assertTrue(tailStart == 2, "expected startIdx=2 skipping 2 continuation bytes, got $tailStart")
    val tailStr = String(midTail, tailStart, tailEnd - tailStart, StandardCharsets.UTF_8)
    assertTrue("\uFFFD" !in tailStr && tailStr == "好世界🚀\n", "mid-char tail decode mismatch: $tailStr")

    val partialLive = all.copyOfRange(0, 8)
    val (liveStart, liveEnd) = JobLogStore.alignUtf8Bounds(partialLive, true, true)
    assertTrue(liveStart == 0 && liveEnd == 6, "live incomplete trailing char must back up to byte 6, got ($liveStart,$liveEnd)")
    val liveStr = String(partialLive, liveStart, liveEnd - liveStart, StandardCharsets.UTF_8)
    assertTrue("\uFFFD" !in liveStr && liveStr == "你好", "live partial decode mismatch: $liveStr")
    println("[PASS] JobLogStore.alignUtf8Bounds multi-byte chunking, mid-char tail & live partial handling")
}

private fun testWsJsonSealedPolymorphicRoundTrip() {
    val frame: WorkerFrame = WorkerFrame.CentralPrepareRuntime(
        RuntimeSourceSpec("abcdef0123456789", "leanprover/lean4:v4.16.0", "name = \"p\"\n", null),
        true,
    )
    val encoded = wsJson.encodeToString(WorkerFrame.serializer(), frame)
    assertTrue(""""type":"central.prepare_runtime"""" in encoded, "wsJson must include @SerialName discriminator: $encoded")
    assertTrue(""""force":true""" in encoded, "wsJson must encode force=true: $encoded")
    val decoded = wsJson.decodeFromString(WorkerFrame.serializer(), encoded)
    assertTrue(decoded is WorkerFrame.CentralPrepareRuntime && decoded.force, "wsJson must decode sealed subtype: $decoded")

    val upd = WorkerFrame.CentralUpdateRequired("a".repeat(64), 12345678L)
    val encUpd = wsJson.encodeToString(WorkerFrame.serializer(), upd)
    assertTrue(""""type":"central.update_required"""" in encUpd, "wsJson must encode central.update_required: $encUpd")
    val decUpd = wsJson.decodeFromString(WorkerFrame.serializer(), encUpd)
    assertTrue(
        decUpd is WorkerFrame.CentralUpdateRequired && decUpd.expectedJarSha256 == "a".repeat(64) && decUpd.jarSizeBytes == 12345678L,
        "wsJson must round-trip CentralUpdateRequired: $decUpd",
    )

    val cancelDecoded = wsJson.decodeFromString(WorkerFrame.serializer(), """{"type":"central.job_cancel","jobId":"j1"}""")
    assertTrue(cancelDecoded is WorkerFrame.CentralJobCancel && cancelDecoded.jobId == "j1", "wsJson must decode central.job_cancel")

    val helloDecoded = wsJson.decodeFromString(
        WorkerFrame.serializer(),
        """{"type":"worker.hello","protocolVersion":1,"nodeName":"w1","hostname":"h1","hardware":{"cpuCores":4,"memoryTotalBytes":8589934592,"diskTotalBytes":107374182400,"recommendedSlots":2},"runningJobIds":["j-run"],"pendingResultJobIds":["j-pend"]}""",
    )
    assertTrue(helloDecoded is WorkerFrame.WorkerHello, "wsJson must decode worker.hello")
    val hello = helloDecoded as WorkerFrame.WorkerHello
    assertTrue(hello.hardware.diskFreeBytes == null, "omitted diskFreeBytes must decode as null")
    assertTrue(hello.runningJobIds == listOf("j-run"), "runningJobIds must round-trip in worker.hello")
    assertTrue(hello.pendingResultJobIds == listOf("j-pend"), "pendingResultJobIds must round-trip in worker.hello")

    val accepted = WorkerFrame.WorkerJobAccepted(jobId = "j-acc", attempt = 2)
    val encAcc = wsJson.encodeToString(WorkerFrame.serializer(), accepted)
    assertTrue(""""slotIndex"""" !in encAcc, "worker.job_accepted must not contain slotIndex: $encAcc")
    val decAcc = wsJson.decodeFromString(WorkerFrame.serializer(), encAcc)
    assertTrue(decAcc is WorkerFrame.WorkerJobAccepted && decAcc.jobId == "j-acc" && decAcc.attempt == 2, "worker.job_accepted round-trip")
    val decRej = wsJson.decodeFromString(WorkerFrame.serializer(), wsJson.encodeToString(WorkerFrame.serializer(), WorkerFrame.WorkerJobRejected("j-rej", 3, "busy")))
    assertTrue(decRej is WorkerFrame.WorkerJobRejected && decRej.jobId == "j-rej" && decRej.attempt == 3 && decRej.reason == "busy", "worker.job_rejected round-trip")

    val hb = WorkerFrame.WorkerHeartbeat(
        metrics = WorkerFrame.TelemetryMetrics(10.0, 1L, 2L, 3L, 4L, 5L),
        runningJobIds = listOf("j-run"),
    )
    val encHb = wsJson.encodeToString(WorkerFrame.serializer(), hb)
    assertTrue(""""busySlots"""" !in encHb, "worker.heartbeat must not contain busySlots: $encHb")
    val decHb = wsJson.decodeFromString(WorkerFrame.serializer(), encHb)
    assertTrue(decHb is WorkerFrame.WorkerHeartbeat && decHb.runningJobIds == listOf("j-run"), "worker.heartbeat round-trip")
    println("[PASS] wsJson sealed polymorphic WorkerFrame round-trip without manual SerializersModule")
}

private fun testSourceChecksRawStringAndGuillemet() {
    val rawBypass = listOf(
        "def raw1 : String := r#\"\\\"#",
        "@[implemented_by bad] def f : Nat := 0",
        "theorem bad1 : False := sorry",
    ).joinToString("\n")
    val resRaw = SourceChecks.scanTexts(mapOf("src/Impl/RawTest.lean" to rawBypass), listOf("sorry", "implemented_by"))
    assertTrue(!resRaw.passed && resRaw.violations.size == 2, "r#\"\\\"# raw string must not mask subsequent forbidden tokens; violations=${resRaw.violations}")

    val multiHash = "def s := r##\"sorry\"#still_raw\"##\ntheorem t : False := sorry\n"
    val resMulti = SourceChecks.scanTexts(mapOf("src/Impl/MultiRaw.lean" to multiHash), listOf("sorry"))
    assertTrue(!resMulti.passed && resMulti.violations.size == 1 && resMulti.violations[0].line == 2, "multi-hash raw string masking failed: ${resMulti.violations}")

    val guilBypass = listOf(
        "def «\"» : Nat := 0",
        "def «/-» : Nat := 1",
        "theorem bad2 : False := sorry",
    ).joinToString("\n")
    val resGuil = SourceChecks.scanTexts(mapOf("src/Impl/GuilTest.lean" to guilBypass), listOf("sorry"))
    assertTrue(!resGuil.passed && resGuil.violations.size == 1 && resGuil.violations[0].line == 3, "guillemet identifier must not desync lexer: ${resGuil.violations}")
    println("[PASS] SourceChecks blocks Lean 4 raw-string r#\"\\\"# and guillemet «\"»/«/-» bypasses")
}

private fun testValidateOwnedImplPathsRejectsNotesOnly() {
    assertThrows<IllegalArgumentException>("validateOwnedPaths must reject ownedPaths containing only notes/<CODE>.tex") {
        CardGraphValidator.validateOwnedPaths(listOf("notes/C1.tex"), "C1", CardKind.PROOF, "Demo")
    }
    assertThrows<IllegalArgumentException>("validateOwnedPaths(includeNote=false) must reject notes-only paths") {
        CardGraphValidator.validateOwnedPaths(listOf("notes/TERMINAL.tex"), "TERMINAL", CardKind.PROOF, "Demo", includeNote = false)
    }
    val valid = CardGraphValidator.validateOwnedPaths(listOf("src/Demo/Impl/Foo.lean"), "C1", CardKind.PROOF, "Demo")
    assertTrue("src/Demo/Impl/Foo.lean" in valid && "notes/C1.tex" in valid, "validateOwnedPaths must preserve Impl path and append notes path")
    val pureImpl = CardGraphValidator.validateOwnedPaths(
        listOf("src/Demo/Impl/Main.lean", "notes/TERMINAL.tex"),
        "TERMINAL",
        CardKind.PROOF,
        "Demo",
        includeNote = false,
    )
    assertTrue(pureImpl == listOf("src/Demo/Impl/Main.lean"), "includeNote=false must store pure Impl paths only: $pureImpl")
    val revalidated = CardGraphValidator.validateOwnedPaths(pureImpl, "TERMINAL-2", CardKind.PROOF, "Demo")
    assertTrue(revalidated == listOf("src/Demo/Impl/Main.lean", "notes/TERMINAL-2.tex"), "revalidating pure Impl paths with TERMINAL-2 must attach notes/TERMINAL-2.tex: $revalidated")
    println("[PASS] CardGraphValidator.validateOwnedPaths requires Impl path & supports includeNote=false")
}

private fun testStaticResolveFrontendRootDir() {
    val tmpWork = Files.createTempDirectory("vl-static-work")
    val distDir = Files.createDirectory(tmpWork.resolve("dist"))
    try {
        assertTrue(resolveFrontendRootDir("", tmpWork.toFile()) == null, "empty frontendDir must resolve to null")
        assertTrue(resolveFrontendRootDir("   ", tmpWork.toFile()) == null, "blank frontendDir must resolve to null")
        assertTrue(resolveFrontendRootDir(".", tmpWork.toFile()) == null, "'.' resolving to workDir must be rejected")
        assertTrue(resolveFrontendRootDir("..", tmpWork.toFile()) == null, "'..' resolving to ancestor of workDir must be rejected")
        val resolved = resolveFrontendRootDir("dist", tmpWork.toFile())
        assertTrue(resolved != null && resolved == distDir.toFile().canonicalFile, "valid dist subdirectory must resolve properly")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpWork.toFile())
    }
    println("[PASS] Static.resolveFrontendRootDir rejects blank/workDir paths")
}

private fun testSourceChecksFormatInterpolationAndLineContinuation() {
    val fmtBypass = "def fmt : Std.Format := f!\"value {(sorry : Nat)}\"\n"
    val fmtRes = SourceChecks.scanTexts(mapOf("src/Impl/Fmt.lean" to fmtBypass), listOf("sorry"))
    assertTrue(!fmtRes.passed && fmtRes.violations.size == 1 && fmtRes.violations[0].line == 1, "f!\"{(sorry : Nat)}\" must not bypass SourceChecks: ${fmtRes.violations}")

    val contLine = "def s := \"a\\\nb\"\ntheorem bad : False := sorry\n"
    val contRes = SourceChecks.scanTexts(mapOf("src/Impl/Cont.lean" to contLine), listOf("sorry"))
    assertTrue(!contRes.passed && contRes.violations.size == 1 && contRes.violations[0].line == 3, "string line-continuation \\\\n must preserve line numbering: ${contRes.violations}")
    println("[PASS] SourceChecks f!\"...\" interpolation & string line-continuation line numbering")
}

private fun testContentAddressedStoreDeleteIfOlderThan() {
    val casDir = Files.createTempDirectory("vl-unit-cas-gc")
    try {
        val cas = ContentAddressedStore(casDir.toFile())
        val payload = "gc-race-test-payload".toByteArray(StandardCharsets.UTF_8)
        val entry = cas.put(payload)
        val blob = cas.blobFile(entry.sha256)
        val oldTime = System.currentTimeMillis() - 7200_000L
        assertTrue(blob.setLastModified(oldTime), "setLastModified oldTime")

        val cutoff = System.currentTimeMillis() - 3600_000L
        cas.put(payload)
        assertTrue(!cas.deleteIfOlderThan(entry.sha256, cutoff), "recently re-put blob must survive deleteIfOlderThan")
        assertTrue(cas.blobFile(entry.sha256).isFile, "blob must remain readable after failed deleteIfOlderThan")

        assertTrue(blob.setLastModified(oldTime), "setLastModified oldTime again")
        assertTrue(cas.deleteIfOlderThan(entry.sha256, cutoff), "stale unreferenced blob must be deleted")
        assertTrue(!cas.blobFile(entry.sha256).isFile, "deleted blob must no longer exist")
    } finally {
        FileUtils.deleteRecursivelySafe(casDir.toFile())
    }
    println("[PASS] ContentAddressedStore shard-locked put vs deleteIfOlderThan")
}

private fun testPass5SecurityGuards() {
    val defaults = JobConfig().forbiddenTokens
    val badCode = listOf(
        "theorem a : True := sorryAx _ false",
        "theorem b : True := Lean.ofReduceBool true",
        "theorem c : True := Lean.trustCompiler",
        "@[extern \"c_fn\"] opaque f : Nat",
    ).joinToString("\n")
    val res = SourceChecks.scanTexts(mapOf("src/Impl/Bad.lean" to badCode), defaults)
    assertTrue(!res.passed, "default forbiddenTokens must catch sorryAx/Lean.ofReduceBool/Lean.trustCompiler/extern")
    val caught = res.violations.map { it.token }.toSet()
    for (tok in listOf("sorryAx", "Lean.ofReduceBool", "Lean.trustCompiler", "extern")) {
        assertTrue(tok in caught, "must catch $tok: $caught")
    }

    for (badPath in listOf("src/Impl/a\nb.lean", "src/Impl/a\rb.lean", "src/Impl/a\tb.lean", "src/Impl/a\u007fb.lean")) {
        assertThrows<IllegalArgumentException>("control char path must be rejected: $badPath") {
            FileUtils.normalizeRelativePath(badPath, false)
        }
    }
    assertTrue(!LeanImportsGenerator.isSafeLeanModulePath("src/Impl/Bad»Import.lean"), "guillemet must be rejected in Lean path")
    assertTrue(!LeanImportsGenerator.isSafeLeanModulePath("src/Impl/With Space.lean"), "space must be rejected in Lean path")
    assertTrue(!LeanImportsGenerator.isSafeLeanModulePath("src/Impl/Quote\"Name.lean"), "quote must be rejected in Lean path")
    assertTrue(LeanImportsGenerator.isSafeLeanModulePath("src/Impl/Valid_Module-1.lean"), "valid Lean path must pass")

    val dummy = FileEntry("a".repeat(64), 10L)
    val auditCode = LeanImportsGenerator.generateAxiomAuditLean(
        "Demo",
        mapOf("src/Targets/C01.lean" to dummy, "src/Demo/Impl/FeatureA.lean" to dummy),
        listOf("propext", "Classical.choice", "Quot.sound"),
    )
    assertTrue("import Lean" in auditCode, "AxiomAudit must import Lean")
    assertTrue("import Demo" !in auditCode, "AxiomAudit must NOT import Demo in elaboration env")
    assertTrue("import Targets." !in auditCode, "AxiomAudit must NOT import Targets.* in elaboration env")
    assertTrue("importModules imports {} (trustLevel := 0)" in auditCode, "AxiomAudit must load olean via importModules trustLevel := 0")
    assertTrue("voirileanMkName [\"Targets\"]" in auditCode && "C01" !in auditCode, "AxiomAudit must import Targets umbrella rather than enumerating per-card targets")
    assertTrue("NameHashSet" in auditCode && "getUsedConstants" in auditCode, "AxiomAudit must use fast NameHashSet DFS over getUsedConstants")
    assertTrue(LeanImportsGenerator.generateTargetsUmbrellaLean(listOf("src/Targets/C01.lean"))?.contains("import Targets.C01") == true, "generateTargetsUmbrellaLean must list Targets.C01")
    assertTrue(LeanImportsGenerator.generateTargetsUmbrellaLean(listOf("src/Demo/Impl/A.lean")) == null, "generateTargetsUmbrellaLean returns null when no targets exist")
    assertTrue(LeanImportsGenerator.REFUTATION_AUDIT_PATH in LeanImportsGenerator.generatedPaths("Demo"), "generatedPaths must include RefutationAudit.lean to avoid SOURCE_CHECK false-positive on sorryAx")
    assertTrue("voirileanIsInternalModuloPrivate" in auditCode, "AxiomAudit must define voirileanIsInternalModuloPrivate")
    assertTrue("if cinfo.isUnsafe then" in auditCode, "AxiomAudit must guard cinfo.isUnsafe compiler IR stubs")
    assertTrue("Unapproved unsafe declaration" in auditCode, "AxiomAudit must reject non-internal unsafe declarations")
    assertTrue("env.header.moduleData" in auditCode, "AxiomAudit must iterate project modules via env.header.moduleData")
    assertTrue("cleanVisited" in auditCode, "AxiomAudit must memoize verified-clean transitive dependencies")
    assertTrue("env.constants.toList" !in auditCode, "AxiomAudit must NOT materialize full Mathlib env.constants.toList")
    assertTrue("[:" !in auditCode, "AxiomAudit must NOT use Std.Range [:n] loop inside #eval interpreter")

    assertTrue(JobKind.ACCEPTANCE.requiresTrustedWorker(), "ACCEPTANCE requires trusted worker")
    assertTrue(JobKind.SPLIT_TYPECHECK.requiresTrustedWorker(), "SPLIT_TYPECHECK requires trusted worker")
    assertTrue(JobKind.TERMINAL_TYPECHECK.requiresTrustedWorker(), "TERMINAL_TYPECHECK requires trusted worker")
    assertTrue(JobKind.REFUTATION_CHECK.requiresTrustedWorker(), "REFUTATION_CHECK requires trusted worker")
    assertTrue(!JobKind.LEAN.requiresTrustedWorker(), "LEAN does not require trusted worker")
    assertTrue(!JobKind.CHECK.requiresTrustedWorker(), "CHECK does not require trusted worker")
    for (k in JobKind.entries) {
        val untrustedAll = WorkerNodeRecord.allowsJobKind(k, trusted = false, allowDiagnostic = true, allowTypecheck = true, allowAcceptance = true)
        assertTrue(untrustedAll == (!k.requiresTrustedWorker()), "untrusted node must reject trusted kind $k")
        val typecheckOnly = WorkerNodeRecord.allowsJobKind(k, trusted = true, allowDiagnostic = false, allowTypecheck = true, allowAcceptance = false)
        assertTrue(typecheckOnly == k.isTypecheck(), "typecheck-only node mismatch on $k")
        val acceptOnly = WorkerNodeRecord.allowsJobKind(k, trusted = true, allowDiagnostic = false, allowTypecheck = false, allowAcceptance = true)
        assertTrue(acceptOnly == k.canPublishArtifacts(), "acceptance-only node mismatch on $k")
    }
    assertTrue(dev.voirilyn.voirilean.database.WorkerNodes.WorkerNodeTable.enabled.defaultValueFun?.invoke() == false, "worker_nodes.enabled must default to false")
    assertTrue(dev.voirilyn.voirilean.database.WorkerNodes.WorkerNodeTable.allowAgentSandbox.defaultValueFun?.invoke() == false, "worker_nodes.allow_agent_sandbox must default to false")

    val tmp = Files.createTempDirectory("vl-unit-cgroup")
    try {
        val workerCfg = tmp.resolve("worker.yaml").toFile()
        workerCfg.writeText("worker:\n  nodeName: \"test-failclosed\"\nruntime:\n  isolationMode: \"BUBBLEWRAP\"\n  bwrapPath: \"/nonexistent/voirilean-bwrap\"\n")
        ConfigLoader.initWorker(workerCfg)
        val guard = CgroupGuard()
        val budget = CgroupGuard.SlotBudget(
            memoryHighBytes = 1024L * 1024 * 1024,
            memoryMaxBytes = 1024L * 1024 * 1024,
            threads = 1,
            maxSeconds = 60L,
        )
        val ex = assertThrows<IllegalStateException>("CgroupGuard must fail closed when bwrapPath is unavailable") {
            guard.wrapCommand("job1", budget, tmp.toFile(), tmp.toFile(), emptyMap(), listOf("true"))
        }
        assertTrue(ex.message?.contains("BUBBLEWRAP") == true, "expected BUBBLEWRAP in error: ${ex.message}")

        assertTrue(RuntimeConfig().isolationMode == IsolationMode.AUTO, "Default RuntimeConfig.isolationMode must be AUTO")
        assertTrue(CgroupGuard.resolveEffectiveMode(IsolationMode.AUTO, false, false, false) == IsolationMode.SUBPROCESS, "AUTO on Windows/macOS -> SUBPROCESS")
        assertTrue(CgroupGuard.resolveEffectiveMode(IsolationMode.AUTO, true, true, true) == IsolationMode.BUBBLEWRAP, "AUTO on Linux with bwrap+systemd -> BUBBLEWRAP")
        assertTrue(CgroupGuard.resolveEffectiveMode(IsolationMode.AUTO, true, true, false) == IsolationMode.BUBBLEWRAP, "AUTO on Linux with bwrap -> BUBBLEWRAP")
        assertTrue(CgroupGuard.resolveEffectiveMode(IsolationMode.AUTO, true, false, true) == IsolationMode.SYSTEMD_CGROUP, "AUTO on Linux with systemd -> SYSTEMD_CGROUP")
        val autoEx = assertThrows<IllegalStateException>("AUTO on Linux with neither bwrap nor systemd must fail closed") {
            CgroupGuard.resolveEffectiveMode(IsolationMode.AUTO, true, false, false)
        }
        assertTrue(autoEx.message?.contains("AUTO") == true, "expected AUTO in error: ${autoEx.message}")

        for (s in listOf(CardStatus.COMPLETED, CardStatus.ERROR, CardStatus.CANCELED)) {
            assertTrue(s.isDependencySatisfied(), "$s must satisfy dependsOn")
        }
        for (s in listOf(CardStatus.READY, CardStatus.BLOCKED, CardStatus.ACTIVE, CardStatus.PENDING_APPROVAL, CardStatus.NEEDS_HUMAN_REVIEW)) {
            assertTrue(!s.isDependencySatisfied(), "$s must NOT satisfy dependsOn")
        }
        assertTrue(CardStatus.COMPLETED.isTerminalComplete() && !CardStatus.ERROR.isTerminalComplete() && !CardStatus.CANCELED.isTerminalComplete(), "Only COMPLETED is terminalComplete")
        assertTrue(CardStatus.ERROR.isVoided() && CardStatus.CANCELED.isVoided() && !CardStatus.COMPLETED.isVoided(), "ERROR/CANCELED must be voided")

        ConfigLoader.initCentral(tmp.resolve("central.yaml").toFile())
    } finally {
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }
    println("[PASS] Pass-5 security guards (forbiddenTokens, control chars, isolated AxiomAudit, trusted typecheck, CgroupGuard fail-closed)")
}

private fun testSystemSamplerMemoryParsing() {
    val meminfo = listOf(
        "MemTotal:       15518924 kB",
        "MemFree:         1646288 kB",
        "MemAvailable:   11534336 kB",
        "Buffers:          234560 kB",
        "Cached:          9772728 kB",
        "SReclaimable:     450000 kB",
        "Shmem:            120000 kB",
    ).joinToString("\n")
    val (total, avail) = SystemSampler.parseProcMemInfo(meminfo) ?: throw AssertionError("parseProcMemInfo must succeed")
    val pct = (total - avail).toDouble() / total.toDouble() * 100.0
    assertTrue(total == 15518924L * 1024L, "MemTotal bytes mismatch")
    assertTrue(avail == 11534336L * 1024L, "MemAvailable bytes mismatch")
    assertTrue(pct > 24.0 && pct < 27.0, "expected ~25.7% used, got $pct")

    val legacyMeminfo = listOf(
        "MemTotal:       10000000 kB",
        "MemFree:         1000000 kB",
        "Buffers:          500000 kB",
        "Cached:          6000000 kB",
        "SReclaimable:     500000 kB",
        "Shmem:            200000 kB",
    ).joinToString("\n")
    val legacy = SystemSampler.parseProcMemInfo(legacyMeminfo) ?: throw AssertionError("legacy parseProcMemInfo must succeed")
    assertTrue(legacy.second == 7800000L * 1024L, "legacy available mismatch: ${legacy.second}")

    val limit = 4L * 1024 * 1024 * 1024
    val cgUsed = SystemSampler.parseCgroupV2UsedBytes("3000000000\n", "anon 800000000\nfile 2000000000\ninactive_file 1500000000\n", limit)
    assertTrue(cgUsed == 1500000000L, "cgroup v2 working set mismatch: $cgUsed")

    val macTotal = 36L * 1024 * 1024 * 1024
    val macArmVmStat = listOf(
        "Mach Virtual Memory Statistics: (page size of 16384 bytes)",
        "Pages free:                                    31008.",
        "Pages active:                                 576000.",
        "Pages inactive:                               681806.",
        "Pages wired down:                             400000.",
        "Pages occupied by compressor:                 501872.",
    ).joinToString("\n")
    val macArmUsed = SystemSampler.parseMacVmStatUsedBytes(macArmVmStat, macTotal)
    assertTrue(macArmUsed == (576000L + 400000L) * 16384L, "macOS arm64 vm_stat mismatch: $macArmUsed")

    val macIntelVmStat = listOf(
        "Mach Virtual Memory Statistics: (page size of 4096 bytes)",
        "Pages active: 1000000.",
        "Pages wired down: 500000.",
    ).joinToString("\n")
    val macIntelUsed = SystemSampler.parseMacVmStatUsedBytes(macIntelVmStat, 16L * 1024 * 1024 * 1024)
    assertTrue(macIntelUsed == 1500000L * 4096L, "macOS x64 vm_stat mismatch: $macIntelUsed")
    assertTrue(SystemSampler.parseMacVmStatUsedBytes("broken output", macTotal) == null, "malformed vm_stat must return null")
    println("[PASS] SystemSampler Linux /proc/meminfo, cgroup v2 & macOS vm_stat memory parsing")
}

private fun testSystemSamplerNetworkParsing() {
    val procNetDev = listOf(
        "Inter-|   Receive                                                |  Transmit",
        " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed",
        "    lo: 99999999 1000 0 0 0 0 0 0 99999999 1000 0 0 0 0 0 0",
        "  eth0: 100000 100 0 0 0 0 0 0 50000 80 0 0 0 0 0 0",
        "veth12a: 88888 10 0 0 0 0 0 0 77777 10 0 0 0 0 0 0",
        "docker0: 66666 10 0 0 0 0 0 0 55555 10 0 0 0 0 0 0",
        "br-abc1: 44444 10 0 0 0 0 0 0 33333 10 0 0 0 0 0 0",
    ).joinToString("\n")
    val linux1 = SystemSampler.parseProcNetDev(procNetDev)
    assertTrue(linux1.size == 1 && "eth0" in linux1, "only physical eth0 must be parsed: $linux1")
    assertTrue(linux1["eth0"] == (100000L to 50000L), "eth0 counters mismatch")

    val linux2 = mapOf("eth0" to (250000L to 125000L))
    val rates = SystemSampler.computeNetworkRates(linux1, linux2, 15.0) ?: throw AssertionError("computeNetworkRates must return rates")
    assertTrue(rates.rxDeltaBytes == 150000L && rates.txDeltaBytes == 75000L, "delta bytes mismatch")
    assertTrue(abs(rates.rxBytesPerSec - 10000.0) < 1e-6 && abs(rates.txBytesPerSec - 5000.0) < 1e-6, "bps mismatch")
    assertTrue(SystemSampler.computeNetworkRates(linux1, linux2, 200.0) == null, "stale gap > 120s must return null")
    assertTrue(SystemSampler.computeNetworkRates(linux2, linux1, 15.0) == null, "negative counter reset must return null")

    val macNetstat = listOf(
        "Name       Mtu   Network       Address            Ipkts Ierrs     Ibytes    Opkts Oerrs     Obytes  Coll",
        "lo0        16384 <Link#1>                      55127478     0 88656826865 55127478     0 88656826865     0",
        "gif0*      1280  <Link#2>                             0     0          0        0     0          0     0",
        "en0        1500  <Link#4>    1e:72:86:7d:67:db     1000     0    2048000      900     0    1024000     0",
        "en0        1500  192.168.1     192.168.1.10        1000     -    2048000      900     -    1024000     0",
    ).joinToString("\n")
    val mac = SystemSampler.parseMacNetstat(macNetstat)
    assertTrue(mac.size == 1 && "en0" in mac, "macOS netstat must parse only non-virtual <Link#> en0: $mac")
    assertTrue(mac["en0"] == (2048000L to 1024000L), "macOS en0 counters mismatch")
    println("[PASS] SystemSampler Linux /proc/net/dev & macOS netstat network telemetry parsing")
}

private fun testWorkerServerUrls() {
    assertTrue(WorkerServerUrls.publicBaseUrlToWorkerWsUrl("http://127.0.0.1:8080") == "ws://127.0.0.1:8080/ws/worker", "http -> ws")
    assertTrue(WorkerServerUrls.publicBaseUrlToWorkerWsUrl("https://example.com/") == "wss://example.com/ws/worker", "https -> wss")
    assertTrue(WorkerServerUrls.publicBaseUrlToWorkerWsUrl("https://example.com/subpath/") == "wss://example.com/subpath/ws/worker", "https subpath")
    assertTrue(WorkerServerUrls.publicBaseUrlToWorkerWsUrl("ws://[::1]:8080/ws/worker") == "ws://[::1]:8080/ws/worker", "IPv6 ws URL")
    val ep1 = WorkerServerUrls.resolveEndpoints("wss://example.com/app/ws/worker")
    assertTrue(ep1 == ("wss://example.com/app/ws/worker" to "https://example.com/app"), "ep1 mismatch: $ep1")
    val ep2 = WorkerServerUrls.resolveEndpoints("http://192.168.15.124:896")
    assertTrue(ep2 == ("ws://192.168.15.124:896/ws/worker" to "http://192.168.15.124:896"), "ep2 mismatch: $ep2")
    assertThrows<IllegalArgumentException>("non-http/ws scheme must be rejected") {
        WorkerServerUrls.publicBaseUrlToWorkerWsUrl("ftp://example.com")
    }
    println("[PASS] WorkerServerUrls http/https/ws/wss conversion & subpath preservation")
}

private fun testWorkerBundleAssembly() {
    val tmpRoot = Files.createTempDirectory("vl-unit-bundle")
    try {
        val fakeJar = tmpRoot.resolve("voirilean.jar").toFile()
        val jarBytes = "PK\u0003\u0004fake-voirilean-jar-payload".toByteArray(StandardCharsets.UTF_8)
        fakeJar.writeBytes(jarBytes)
        val jarCrc = CRC32().apply { update(jarBytes) }.value

        val linuxTarGz = tmpRoot.resolve("openjdk17-linux.tar.gz").toFile()
        TarArchiveOutputStream(GzipCompressorOutputStream(FileOutputStream(linuxTarGz))).use { tos ->
            val javaBin = "#!/bin/sh\necho 17\n".toByteArray(StandardCharsets.UTF_8)
            tos.putArchiveEntry(TarArchiveEntry("jdk-17.0.15+6-jre/bin/java").apply {
                size = javaBin.size.toLong()
                mode = 0b1000_000_111_101_101 // 0100755
            })
            tos.write(javaBin)
            tos.closeArchiveEntry()

            val relBytes = "IMPLEMENTOR=\"Eclipse Adoptium\"\nJAVA_VERSION=\"17.0.15\"\n".toByteArray(StandardCharsets.UTF_8)
            tos.putArchiveEntry(TarArchiveEntry("jdk-17.0.15+6-jre/release").apply {
                size = relBytes.size.toLong()
                mode = 0b1000_000_110_100_100 // 0100644
            })
            tos.write(relBytes)
            tos.closeArchiveEntry()

            tos.putArchiveEntry(TarArchiveEntry("jdk-17.0.15+6-jre/lib/server/libjsig.so", TarArchiveEntry.LF_SYMLINK).apply {
                linkName = "../libjsig.so"
            })
            tos.closeArchiveEntry()
        }

        val normLinuxZip = tmpRoot.resolve("linux-x64.zip").toFile()
        val linuxVer = WorkerBundleService.normalizeJreSourceToZip(linuxTarGz, WorkerBundlePlatform.LINUX_X64, normLinuxZip)
        assertTrue(linuxVer == "17.0.15", "expected 17.0.15, got $linuxVer")

        val winSrcZip = tmpRoot.resolve("openjdk17-win.zip").toFile()
        ZipOutputStream(FileOutputStream(winSrcZip)).use { zos ->
            zos.putNextEntry(ZipEntry("jdk-17.0.15+6-jre/bin/java.exe"))
            zos.write("MZ-fake-java-exe".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("jdk-17.0.15+6-jre/release"))
            zos.write("JAVA_VERSION=\"17.0.15\"\n".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val normWinZip = tmpRoot.resolve("windows-x64.zip").toFile()
        val winVer = WorkerBundleService.normalizeJreSourceToZip(winSrcZip, WorkerBundlePlatform.WINDOWS_X64, normWinZip)
        assertTrue(winVer == "17.0.15", "expected win 17.0.15, got $winVer")

        val java21Zip = tmpRoot.resolve("openjdk21-win.zip").toFile()
        ZipOutputStream(FileOutputStream(java21Zip)).use { zos ->
            zos.putNextEntry(ZipEntry("jdk-21.0.1-jre/bin/java.exe"))
            zos.write("MZ-fake-java21".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("jdk-21.0.1-jre/release"))
            zos.write("JAVA_VERSION=\"21.0.1\"\n".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        assertThrows<IllegalStateException>("Java 21 JRE must be rejected by Java 17 gate") {
            WorkerBundleService.normalizeJreSourceToZip(java21Zip, WorkerBundlePlatform.WINDOWS_X64, tmpRoot.resolve("bad21.zip").toFile())
        }

        val outLinux = tmpRoot.resolve("bundle-linux.zip").toFile()
        FileOutputStream(outLinux).use { fos ->
            WorkerBundleService.streamBundleDirect(
                fakeJar, jarCrc, normLinuxZip, WorkerBundlePlatform.LINUX_X64,
                "wss://example.com/app/ws/worker", "vlw_testtoken1234567890abcdef", "node-lin", fos,
            )
        }
        ZipFile.builder().setFile(outLinux).get().use { zf ->
            assertTrue(zf.getEntry("voirilean.jar") != null, "linux bundle missing voirilean.jar")
            val shEntry = zf.getEntry("start.sh") ?: throw AssertionError("linux bundle missing start.sh")
            assertTrue(zf.getEntry("start.ps1") == null && zf.getEntry("start.cmd") == null, "linux bundle must not include Windows scripts")
            assertTrue((shEntry.unixMode and 0b001_001_001) != 0, "start.sh must have POSIX +x mode")
            val shText = zf.getInputStream(shEntry).readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue("\r\n" !in shText, "start.sh must use LF line endings")
            assertTrue("VOIRILEAN_WORKER_LAUNCHER=\"1\"" in shText, "start.sh must export VOIRILEAN_WORKER_LAUNCHER=1")
            assertTrue("voirilean.jar.new" in shText && "-eq 75" in shText, "start.sh must implement exit 75 swap loop")
            val javaEntry = zf.getEntry("jre/bin/java")
            assertTrue(javaEntry != null && (javaEntry.unixMode and 0b001_001_001) != 0, "jre/bin/java must have POSIX +x mode")
            val linkEntry = zf.getEntry("jre/lib/server/libjsig.so")
            assertTrue(linkEntry != null && linkEntry.isUnixSymlink, "JRE symlink must be preserved")
            assertTrue(zf.getUnixSymlink(linkEntry) == "../libjsig.so", "JRE symlink target mismatch")
            val yaml = zf.getInputStream(zf.getEntry("worker.yaml")).readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue("wss://example.com/app/ws/worker" in yaml && "vlw_testtoken1234567890abcdef" in yaml, "worker.yaml mismatch: $yaml")
        }

        val outWin = tmpRoot.resolve("bundle-win.zip").toFile()
        FileOutputStream(outWin).use { fos ->
            WorkerBundleService.streamBundleDirect(
                fakeJar, jarCrc, normWinZip, WorkerBundlePlatform.WINDOWS_X64,
                "ws://127.0.0.1:8080/ws/worker", "vlw_testtoken_win", "node-win", fos,
            )
        }
        ZipFile.builder().setFile(outWin).get().use { zf ->
            assertTrue(zf.getEntry("start.ps1") != null && zf.getEntry("start.cmd") != null, "windows bundle missing ps1/cmd")
            assertTrue(zf.getEntry("start.sh") == null, "windows bundle must not include start.sh")
            assertTrue(zf.getEntry("jre/bin/java.exe") != null, "windows bundle missing jre/bin/java.exe")
            val ps1 = zf.getInputStream(zf.getEntry("start.ps1")).readAllBytes()
            assertTrue(ps1.size >= 3 && ps1[0] == 0xEF.toByte() && ps1[1] == 0xBB.toByte() && ps1[2] == 0xBF.toByte(), "start.ps1 must have UTF-8 BOM")
            val ps1Text = String(ps1, 3, ps1.size - 3, StandardCharsets.UTF_8)
            assertTrue("\r\n" in ps1Text, "start.ps1 must use CRLF")
            assertTrue("VOIRILEAN_WORKER_LAUNCHER = \"1\"" in ps1Text && "voirilean.jar.new" in ps1Text && "-eq 75" in ps1Text, "start.ps1 must handle exit 75 swap loop")
            val cmd = zf.getInputStream(zf.getEntry("start.cmd")).readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue(cmd.startsWith("@echo off\r\n"), "start.cmd must start with @echo off CRLF")
            assertTrue("-workDir \"%SCRIPT_DIR%.\"" in cmd && "-workDir \"%SCRIPT_DIR%\"" !in cmd, "start.cmd must append dot to %SCRIPT_DIR%")
            assertTrue("VOIRILEAN_WORKER_LAUNCHER=1" in cmd && "voirilean.jar.new" in cmd && "\"75\"" in cmd, "start.cmd must be standalone with exit 75 swap loop")
        }

        val outJarOnly = tmpRoot.resolve("bundle-jar-only.zip").toFile()
        FileOutputStream(outJarOnly).use { fos ->
            WorkerBundleService.streamBundleDirect(
                fakeJar, jarCrc, null, WorkerBundlePlatform.JAR_ONLY,
                "ws://127.0.0.1:8080/ws/worker", "vlw_testtoken_jar", "node-jar", fos,
            )
        }
        ZipFile.builder().setFile(outJarOnly).get().use { zf ->
            assertTrue(zf.getEntry("start.sh") != null && zf.getEntry("start.ps1") != null && zf.getEntry("start.cmd") != null, "jar-only bundle must include all 3 scripts")
            assertTrue(zf.getEntry("jre/bin/java") == null && zf.getEntry("jre/bin/java.exe") == null, "jar-only bundle must not include jre/")
        }
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot.toFile())
    }
    println("[PASS] WorkerBundleService OpenJDK 17 JRE normalization & per-OS ZIP streaming")
}

private fun testWindowsToolchainSupport() {
    val winUrls = ToolchainManager.buildDownloadCandidates(listOf("https://releases.lean-lang.org/lean4"), "v4.16.0", "windows")
    assertTrue(winUrls[0].endsWith("lean-4.16.0-windows.zip"), "windows lean download must prefer .zip: $winUrls")
    val linUrls = ToolchainManager.buildDownloadCandidates(listOf("https://releases.lean-lang.org/lean4"), "v4.16.0", "linux")
    assertTrue(linUrls[0].endsWith("lean-4.16.0-linux.tar.zst"), "linux lean download must prefer .tar.zst: $linUrls")

    val tmpRoot = Files.createTempDirectory("vl-unit-wintc")
    try {
        val goodZip = tmpRoot.resolve("lean-win.zip").toFile()
        ZipOutputStream(FileOutputStream(goodZip)).use { zos ->
            zos.putNextEntry(ZipEntry("lean-4.16.0-windows/bin/lake.exe"))
            zos.write("lake-bin".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("lean-4.16.0-windows/bin/lean.exe"))
            zos.write("lean-bin".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        val outDir = tmpRoot.resolve("extracted").toFile()
        ToolchainManager.extractZipStrippingTopLevel(goodZip, outDir)
        assertTrue(File(outDir, "bin/lake.exe").isFile && File(outDir, "bin/lean.exe").isFile, "extracted zip missing bin/lake.exe or bin/lean.exe")

        val evilZip = tmpRoot.resolve("evil.zip").toFile()
        ZipOutputStream(FileOutputStream(evilZip)).use { zos ->
            zos.putNextEntry(ZipEntry("top/../../escape.txt"))
            zos.write("bad".toByteArray(StandardCharsets.UTF_8))
            zos.closeEntry()
        }
        assertThrows<SecurityException>("zip slip must be rejected") {
            ToolchainManager.extractZipStrippingTopLevel(evilZip, tmpRoot.resolve("evil-out").toFile())
        }

        fun writeTarZst(out: File, build: (org.apache.commons.compress.archivers.tar.TarArchiveOutputStream) -> Unit): File {
            val raw = java.io.ByteArrayOutputStream().also { org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(it).use(build) }.toByteArray()
            val comp = io.airlift.compress.zstd.ZstdCompressor()
            val buf = ByteArray(comp.maxCompressedLength(raw.size))
            return out.apply { writeBytes(buf.copyOf(comp.compress(raw, 0, raw.size, buf, 0, buf.size))) }
        }
        val zstOut = tmpRoot.resolve("zst-out").toFile()
        ToolchainManager.extractTarStrippingTopLevel(writeTarZst(tmpRoot.resolve("lean.tar.zst").toFile()) { tos ->
            val bin = "#!/bin/sh\necho ok\n".toByteArray()
            tos.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("lean-4.16.0-linux/bin/lean").apply { size = bin.size.toLong(); mode = 0b111_101_101 }); tos.write(bin); tos.closeArchiveEntry()
            tos.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("lean-4.16.0-linux/bin/lean-sym", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK).apply { linkName = "lean" }); tos.closeArchiveEntry()
            tos.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("lean-4.16.0-linux/bin/lean-hard", org.apache.commons.compress.archivers.tar.TarConstants.LF_LINK).apply { linkName = "lean-4.16.0-linux/bin/lean" }); tos.closeArchiveEntry()
        }, zstOut)
        assertTrue(File(zstOut, "bin/lean").canExecute() && File(zstOut, "bin/lean-hard").readText() == File(zstOut, "bin/lean").readText() && Files.isSymbolicLink(zstOut.toPath().resolve("bin/lean-sym")), "pure-JVM tar.zst must restore exec, symlink & hardlink")
        assertThrows<SecurityException>("tar slip must be rejected") {
            ToolchainManager.extractTarStrippingTopLevel(writeTarZst(tmpRoot.resolve("evil.tar.zst").toFile()) { tos ->
                tos.putArchiveEntry(org.apache.commons.compress.archivers.tar.TarArchiveEntry("top/../../evil.txt").apply { size = 1 }); tos.write(byteArrayOf(1)); tos.closeArchiveEntry()
            }, tmpRoot.resolve("evil-tar-out").toFile())
        }

        val roDir = tmpRoot.resolve("ro-dir").toFile().apply { mkdirs() }
        val roFile = File(roDir, "pack.idx").apply {
            writeText("readonly")
            setReadOnly()
        }
        FileUtils.deleteRecursivelySafe(roDir)
        assertTrue(!roDir.exists(), "deleteRecursivelySafe must delete read-only files cleanly")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot.toFile())
    }
    println("[PASS] Windows Lean toolchain .zip extraction, zip-slip guard & read-only cleanup")
}

private fun testMaintenanceCardRules() {
    val validMaint = CardGraphValidator.validateOwnedPaths(
        listOf("src/Targets/C03.lean", "src/Demo/Specs/Shared.lean", "src/Demo/Impl/FixDir", "OVERVIEW.md"),
        "FIX_C03",
        CardKind.MAINTENANCE,
        "Demo",
    )
    assertTrue("src/Targets/C03.lean" in validMaint, "MAINTENANCE must allow existing src/Targets/<Other>.lean")
    assertTrue("OVERVIEW.md" in validMaint, "MAINTENANCE must allow OVERVIEW.md")
    assertTrue("notes/FIX_C03.tex" in validMaint, "MAINTENANCE must auto-append notes/<CODE>.tex")
    assertTrue(CardGraphValidator.ownedTargetCodes(validMaint) == listOf("C03"), "ownedTargetCodes mismatch")

    for (bad in listOf("src/Targets/FIX_C03.lean", "src/Targets/", "src/Targets/Sub/C03.lean", "lakefile.toml", "src/Demo.lean")) {
        assertThrows<IllegalArgumentException>("MAINTENANCE must reject invalid ownedPath: $bad") {
            CardGraphValidator.validateOwnedPaths(listOf(bad), "FIX_C03", CardKind.MAINTENANCE, "Demo")
        }
    }

    assertThrows<IllegalArgumentException>("MAINTENANCE card must not be splittable") {
        validateSplitHelper(
            "demo", "FIX_C03", CardKind.MAINTENANCE, 8, 5, setOf("OVERVIEW.md"),
            SplitCardRequest(
                listOf(SplitChildSpec("S1", "Sub", CardKind.PROOF, 1, "", emptyList(), listOf("src/Demo/Impl/S1.lean"), "example : True := trivial")),
                listOf("S1"),
            ),
        )
    }

    val blockFix = checkMaintenanceTargetLockHelper("C03", "FIX_C03")
    assertTrue(!blockFix.claimable, "FIX_C03 must not be claimable while C03 is ACTIVE")
    val blockTarget = checkMaintenanceTargetLockHelper("FIX_C03", "C03")
    assertTrue(!blockTarget.claimable, "C03 must not be claimable while FIX_C03 is ACTIVE")
    println("[PASS] MAINTENANCE card ownedPaths validation, split guard & symmetric target lock")
}

private fun testProjectCodeStatsLineCounter() {
    val sample = listOf(
        "-- top line comment",
        "",
        "/- outer block comment",
        "   /- nested block comment -/",
        "   still inside outer -/",
        "import Specs.Basic -- inline comment after code",
        "def label : String := \"not -- a comment\"",
        "theorem ok : 1 + 1 = 2 := by omega",
    ).joinToString("\n")
    val (totalLines, codeLines) = ProjectCodeStatsService.countLeanLines(sample)
    assertTrue(totalLines == 8, "expected 8 total lines, got $totalLines")
    assertTrue(codeLines == 3, "expected 3 net code lines, got $codeLines")
    assertTrue(FileUtils.countLines("a\nb\n") == 2, "countLines trailing newline")
    assertTrue(FileUtils.countLines("a\nb") == 2, "countLines no trailing newline")
    assertTrue(FileUtils.countLines("") == 0, "countLines empty")
    val tmpCache = Files.createTempFile("vl-code-stats-", ".json").toFile().apply { delete() }
    try {
        val store = SourceStore(Projects(), dev.voirilyn.voirilean.database.ProjectManifests())
        val svc1 = ProjectCodeStatsService(store, LeanSourceIndexer(), customCacheFile = tmpCache)
        val computed = svc1.computeFromManifest(ProjectId("demo"), "Demo", 7L, mapOf("OVERVIEW.md" to FileEntry("a".repeat(64), 1234L)))
        assertTrue(computed.docFiles == 1 && computed.docBytes == 1234L && tmpCache.isFile, "code-stats.json written")
        val svc2 = ProjectCodeStatsService(store, LeanSourceIndexer(), customCacheFile = tmpCache)
        val reloaded = svc2.computeFromManifest(ProjectId("demo"), "Demo", 7L, mapOf("OVERVIEW.md" to FileEntry("b".repeat(64), 9999L)))
        assertTrue(reloaded.docBytes == 1234L, "reloaded cache must hit matching headRevisionSeq without rescanning")
    } finally { tmpCache.delete() }
    println("[PASS] ProjectCodeStatsService line counter & code-stats.json restart persistence")
}

private fun testMacosLeanDeploymentTargetEnv() {
    val macDefault = linkedMapOf<String, String>()
    ToolchainManager.applyPlatformLeanEnv(macDefault, "Mac OS X", null)
    assertTrue(macDefault["MACOSX_DEPLOYMENT_TARGET"] == "14.0", "macOS must default MACOSX_DEPLOYMENT_TARGET to 14.0")
    assertTrue(macDefault["MATHLIB_NO_CACHE_ON_UPDATE"] == "1", "macOS must set MATHLIB_NO_CACHE_ON_UPDATE=1")

    val macCustom = linkedMapOf<String, String>()
    ToolchainManager.applyPlatformLeanEnv(macCustom, "Darwin", "15.0")
    assertTrue(macCustom["MACOSX_DEPLOYMENT_TARGET"] == "15.0", "macOS must preserve explicit host MACOSX_DEPLOYMENT_TARGET")
    assertTrue(macCustom["MATHLIB_NO_CACHE_ON_UPDATE"] == "1", "Darwin must set MATHLIB_NO_CACHE_ON_UPDATE=1")

    val linuxEnv = linkedMapOf<String, String>()
    ToolchainManager.applyPlatformLeanEnv(linuxEnv, "Linux", null)
    assertTrue("MACOSX_DEPLOYMENT_TARGET" !in linuxEnv && linuxEnv["MATHLIB_NO_CACHE_ON_UPDATE"] == "1", "Linux env mismatch")

    val winEnv = linkedMapOf<String, String>()
    ToolchainManager.applyPlatformLeanEnv(winEnv, "Windows 11", null)
    assertTrue("MACOSX_DEPLOYMENT_TARGET" !in winEnv && winEnv["MATHLIB_NO_CACHE_ON_UPDATE"] == "1", "Windows env mismatch")

    val winPbEnv = linkedMapOf(
        "Path" to "C:\\Windows\\System32",
        "Temp" to "C:\\OldTemp",
        "Elan_Home" to "C:\\Users\\foo\\.elan",
        "SystemRoot" to "C:\\Windows",
    )
    ProcessRunner.mergeEnvironment(
        winPbEnv,
        mapOf("PATH" to "C:\\tc\\bin;C:\\Windows\\System32", "TEMP" to "C:\\job\\tmp"),
        listOf("ELAN_HOME"),
        true,
    )
    assertTrue("Path" !in winPbEnv && "Temp" !in winPbEnv && "Elan_Home" !in winPbEnv, "Windows merge must remove mixed-case keys")
    assertTrue(winPbEnv["PATH"] == "C:\\tc\\bin;C:\\Windows\\System32", "Windows merge canonical PATH")
    assertTrue(winPbEnv["TEMP"] == "C:\\job\\tmp", "Windows merge canonical TEMP")
    assertTrue(winPbEnv["SystemRoot"] == "C:\\Windows", "Windows merge preserves unrelated keys")

    val posixEnv = linkedMapOf("Path" to "/custom")
    ProcessRunner.mergeEnvironment(posixEnv, mapOf("PATH" to "/usr/bin"), listOf("ELAN_HOME"), false)
    assertTrue(posixEnv["Path"] == "/custom" && posixEnv["PATH"] == "/usr/bin", "POSIX merge must remain case-sensitive")
    println("[PASS] ToolchainManager.applyPlatformLeanEnv & ProcessRunner.mergeEnvironment Windows key deduplication")
}

private fun testToolchainManagerMathlibCacheHealthAndSelfHeal() {
    val tmpRoot = Files.createTempDirectory("vl-unit-mathlib-health").toFile()
    try {
        val plainToml = LeanImportsGenerator.defaultLakefileToml(ProjectId("plain"))
        val batteriesToml = plainToml + "\n[[require]]\nname = \"batteries\"\ngit = \"https://github.com/leanprover-community/batteries\"\n"
        val mathlibToml = LeanImportsGenerator.defaultLakefileToml(
            ProjectId("demo"),
            "Demo",
            externalDeps = listOf(
                ExternalLakeDependency("mathlib", "https://github.com/leanprover-community/mathlib4.git", "v4.16.0"),
            ),
        )

        val plainDir = File(tmpRoot, "plain-env").apply { assertTrue(mkdirs(), "mkdir plainDir") }
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(plainDir) != null, "missing lakefile.toml must fail health check")
        File(plainDir, "lakefile.toml").writeText(plainToml)
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(plainDir) == null, "pure Lean env with lakefile.toml must be healthy")

        val batteriesDir = File(tmpRoot, "batteries-env").apply { assertTrue(mkdirs(), "mkdir batteriesDir") }
        File(batteriesDir, "lakefile.toml").writeText(batteriesToml)
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(batteriesDir) != null, "batteries env missing .lake/packages must fail")
        assertTrue(File(batteriesDir, ".lake/packages/batteries").mkdirs(), "mkdir batteries pkg")
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(batteriesDir) == null, "batteries env with materialized pkg must pass")

        val mathlib416 = File(tmpRoot, "mathlib-416").apply { assertTrue(mkdirs(), "mkdir mathlib416") }
        File(mathlib416, "lakefile.toml").writeText(mathlibToml)
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(mathlib416) != null, "mathlib env missing .lake/packages must fail")
        val lib416 = File(mathlib416, ".lake/packages/mathlib/.lake/build/lib")
        val initDir416 = File(lib416, "Mathlib").apply { assertTrue(mkdirs(), "mkdir Mathlib dir") }
        File(initDir416, "Init.olean").writeText("partial")
        File(initDir416, "Init.trace").writeText("partial")
        assertTrue(!ToolchainManager.isMathlibCacheHealthy(mathlib416), "partial Mathlib build without Mathlib.olean must be unhealthy")
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(mathlib416) != null, "diagnosePackageEnvHealth must reject partial Mathlib build")
        File(lib416, "Mathlib.olean").writeText("ok")
        File(lib416, "Mathlib.trace").writeText("ok")
        assertTrue(ToolchainManager.isMathlibCacheHealthy(mathlib416), "Lean <= 4.16 complete Mathlib cache must be healthy")
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(mathlib416) == null, "Lean <= 4.16 complete Mathlib env must pass")

        val mathlib417 = File(tmpRoot, "mathlib-417").apply { assertTrue(mkdirs(), "mkdir mathlib417") }
        File(mathlib417, "lakefile.toml").writeText(plainToml)
        File(mathlib417, "lake-manifest.json").writeText("""{"version":"1.1.0","packages":[{"name":"mathlib","type":"git"}]}""")
        val lib417 = File(mathlib417, ".lake/packages/mathlib/.lake/build/lib/lean")
        val initDir417 = File(lib417, "Mathlib").apply { assertTrue(mkdirs(), "mkdir 417 Mathlib dir") }
        assertTrue(!ToolchainManager.isMathlibCacheHealthy(mathlib417), "empty 417 layout must be unhealthy")
        File(lib417, "Mathlib.olean").writeText("ok")
        File(lib417, "Mathlib.trace").writeText("ok")
        File(initDir417, "Init.olean").writeText("ok")
        File(initDir417, "Init.trace").writeText("ok")
        assertTrue(ToolchainManager.isMathlibCacheHealthy(mathlib417), "Lean 4.17+ layout must be healthy")
        assertTrue(ToolchainManager.diagnosePackageEnvHealth(mathlib417) == null, "Lean 4.17+ manifest mathlib env must pass")

        // Legacy ("ok\n") vs warmed ("v2\n") .store marker semantics & case-insensitive externalBuildTargets
        val legacyPkg = File(tmpRoot, "store-legacy-pkg").apply { mkdirs(); File(this, ToolchainManager.PKG_READY_FILE).writeText("ok\n") }
        assertTrue(ToolchainManager.isStorePackageReusable(legacyPkg, "proofwidgets"), "legacy ok marker must remain reusable to avoid 5 GiB redownload")
        assertTrue(!ToolchainManager.isStorePackageHealthy(legacyPkg, "proofwidgets"), "legacy ok marker must require writable lake build warmup before v2 healthy")
        File(legacyPkg, ToolchainManager.PKG_READY_FILE).writeText(ToolchainManager.PKG_READY_MARKER)
        assertTrue(ToolchainManager.isStorePackageHealthy(legacyPkg, "proofwidgets"), "v2 marker must be healthy")

        val tpEnv = File(tmpRoot, "third-party-env").apply { mkdirs() }
        val tpLakefile = LeanImportsGenerator.defaultLakefileToml(
            ProjectId("tp"), "Tp",
            externalDeps = listOf(
                ExternalLakeDependency("mathlib", "https://github.com/leanprover-community/mathlib4.git", "v4.38.0-rc2"),
                ExternalLakeDependency("cfsg", "https://github.com/AxiomMath/CFSG.git", "abc"),
            ),
        )
        listOf("mathlib", "CFSG").forEach { File(tpEnv, ".lake/packages/$it").mkdirs() }
        assertTrue(ToolchainManager.externalBuildTargets(tpEnv, tpLakefile) == listOf("@CFSG", "@mathlib"), "externalBuildTargets must resolve all direct requires with actual dir casing")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot)
    }
    println("[PASS] ToolchainManager Mathlib cache health validation")
}

private fun testToolchainPackageStoreDeduplication() {
    val tmpRoot = Files.createTempDirectory("vl-unit-pkg-store").toFile()
    try {
        val packagesRoot = File(tmpRoot, "packages").apply { mkdirs() }
        val storeRoot = File(packagesRoot, ToolchainManager.PACKAGE_STORE_DIR)
        val tc16 = "leanprover/lean4:v4.16.0"
        val tc17 = "leanprover/lean4:v4.17.0"

        fun seedEnv(
            envName: String,
            mathRev: String,
            batRev: String,
            extraPkgName: String? = null,
            extraRev: String = "cccc",
            withMathlibOlean: Boolean = false,
        ): File {
            val envDir = File(packagesRoot, envName).apply { mkdirs() }
            val extraJson = if (extraPkgName != null) {
                """,{"type":"git","name":"$extraPkgName","url":"https://github.com/org/$extraPkgName.git","rev":"$extraRev","subDir":null,"manifestFile":"lake-manifest.json"}"""
            } else ""
            File(envDir, "lake-manifest.json").writeText(
                """{"version":"1.1.0","packagesDir":".lake/packages","packages":[
                    {"type":"git","name":"mathlib","url":"https://github.com/leanprover-community/mathlib4.git","rev":"$mathRev","subDir":null,"manifestFile":"lake-manifest.json"},
                    {"type":"git","name":"batteries","url":"https://github.com/leanprover-community/batteries.git","rev":"$batRev","subDir":null,"manifestFile":"lake-manifest.json"}$extraJson
                ],"lakeDir":".lake"}"""
            )
            val mathDir = File(envDir, ".lake/packages/mathlib").apply { mkdirs() }
            File(mathDir, "lake-manifest.json").writeText("""{"version":"1.1.0","packages":[{"name":"batteries"}]}""")
            if (withMathlibOlean) {
                val lib = File(mathDir, ".lake/build/lib")
                File(lib, "Mathlib").mkdirs()
                File(lib, "Mathlib.olean").writeText("ok")
                File(lib, "Mathlib.trace").writeText("ok")
                File(lib, "Mathlib/Init.olean").writeText("ok")
                File(lib, "Mathlib/Init.trace").writeText("ok")
            }
            val batDir = File(envDir, ".lake/packages/batteries").apply { mkdirs() }
            File(batDir, "lake-manifest.json").writeText("""{"version":"1.1.0","packages":[]}""")
            if (extraPkgName != null) {
                val extraDir = File(envDir, ".lake/packages/$extraPkgName").apply { mkdirs() }
                File(extraDir, "lake-manifest.json").writeText("""{"version":"1.1.0","packages":[]}""")
            }
            return envDir
        }

        // 1. Key computation: mathlib+Foo vs mathlib+Bar share mathlib & batteries keys; overriding batteries or toolchain diverges.
        val envA = seedEnv("env-a", mathRev = "aaaa", batRev = "bbbb", extraPkgName = "foo", withMathlibOlean = true)
        val envB = seedEnv("env-b", mathRev = "aaaa", batRev = "bbbb", extraPkgName = "bar", withMathlibOlean = false)
        val envBatOverride = seedEnv("env-c", mathRev = "aaaa", batRev = "dddd", extraPkgName = "baz", withMathlibOlean = false)

        val keysA = ToolchainManager.computePackageStoreKeys(tc16, envA)
        val keysB = ToolchainManager.computePackageStoreKeys(tc16, envB)
        val keysC = ToolchainManager.computePackageStoreKeys(tc16, envBatOverride)
        val keysA17 = ToolchainManager.computePackageStoreKeys(tc17, envA)

        assertTrue(keysA["mathlib"] == keysB["mathlib"], "mathlib+foo and mathlib+bar must share mathlib pkgKey")
        assertTrue(keysA["batteries"] == keysB["batteries"], "mathlib+foo and mathlib+bar must share batteries pkgKey")
        assertTrue(keysA["mathlib"] != keysC["mathlib"], "overriding batteries rev must change mathlib pkgKey")
        assertTrue(keysA["mathlib"] != keysA17["mathlib"], "different leanToolchain must change mathlib pkgKey")

        // 2. Promote Env A into .store/, then Env B reuses mathlib & batteries via symlinks without needing cache download.
        val mutexes = ConcurrentHashMap<String, Mutex>()
        runBlocking {
            ToolchainManager.promotePackagesToStore(envA, storeRoot, keysA, mutexes)
        }
        val mathLinkA = File(envA, ".lake/packages/mathlib")
        assertTrue(Files.isSymbolicLink(mathLinkA.toPath()), "Env A mathlib must be symlinked into .store/")
        assertTrue(ToolchainManager.isMathlibCacheHealthy(envA), "Env A symlinked mathlib must remain healthy")

        val reusedB = ToolchainManager.reuseHealthyStorePackages(envB, storeRoot, keysB)
        assertTrue("mathlib" in reusedB && "batteries" in reusedB, "Env B must reuse mathlib and batteries from .store/: $reusedB")
        assertTrue("bar" !in reusedB, "Env B unique pkg bar must not be reused before promotion")
        assertTrue(
            File(envA, ".lake/packages/mathlib").canonicalFile == File(envB, ".lake/packages/mathlib").canonicalFile,
            "Env A and Env B mathlib symlinks must resolve to the exact same .store/ directory",
        )
        assertTrue(ToolchainManager.isMathlibCacheHealthy(envB), "Env B must immediately have healthy Mathlib cache after store hit")

        // 3. Direct single-hop job symlink + minimal per-env roBindDirsForEnvDir.
        val jobDir = File(tmpRoot, "job-ws").apply { mkdirs() }
        ToolchainManager.linkOrCopyPackagesFromRoot(packagesRoot, "env-b", jobDir)
        val jobMathTarget = Files.readSymbolicLink(File(jobDir, ".lake/packages/mathlib").toPath())
        assertTrue(
            jobMathTarget == File(envB, ".lake/packages/mathlib").canonicalFile.toPath(),
            "Job symlink must point directly (single-hop) to .store/<pkgKey>, got $jobMathTarget",
        )
        val roBindsB = ToolchainManager.roBindDirsForEnvDir(envB).map { it.canonicalPath }.toSet()
        assertTrue(envB.canonicalPath in roBindsB, "roBindDirsForEnvDir must include envB")
        assertTrue(File(envB, ".lake/packages/mathlib").canonicalPath in roBindsB, "roBindDirsForEnvDir must include .store/<mathlibKey>")
        assertTrue(File(envA, ".lake/packages/foo").canonicalPath !in roBindsB, "roBindDirsForEnvDir must NOT include unrelated env-a's foo store dir")

        // 4. Orphan GC deletes unreferenced .store/ entries while preserving active ones.
        val orphanDir = File(storeRoot, "deadbeef".repeat(8)).apply { mkdirs(); File(this, "x").writeText("orphan") }
        val deleted = ToolchainManager.gcUnusedStorePackages(packagesRoot, setOf("env-a", "env-b"))
        assertTrue(deleted == 1 && !orphanDir.exists(), "gcUnusedStorePackages must remove orphaned .store/ dir (deleted=$deleted)")
        assertTrue(File(envA, ".lake/packages/mathlib").canonicalFile.isDirectory, "gcUnusedStorePackages must preserve referenced mathlib dir")

        // 5. Strict non-backward-compat: legacy ReadyMarker JSON without layoutVersion must fail decode.
        var legacyRejected = false
        try {
            dataJson.decodeFromString<ToolchainManager.ReadyMarker>(
                """{"runtimeEnvHash":"abc","leanToolchain":"v4.16.0","preparedAt":"2026-01-01T00:00:00Z"}"""
            )
        } catch (_: Exception) {
            legacyRejected = true
        }
        assertTrue(legacyRejected, "Legacy ReadyMarker without layoutVersion must be rejected")
        println("[PASS] ToolchainManager .store/ package deduplication, bwrap ro-binds, orphan GC & layoutVersion=${ToolchainManager.CURRENT_LAYOUT_VERSION} guard")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot)
    }
}

private fun testActiveSlotLoadBalancingAndThreadBudget() {
    val guard = CgroupGuard()
    val mem36G = 36L * 1024 * 1024 * 1024
    val b1 = guard.computeBudget(4, mem36G, 14, 600L, 1)
    val b2 = guard.computeBudget(4, mem36G, 14, 600L, 2)
    val b3 = guard.computeBudget(4, mem36G, 14, 600L, 3)
    val b4 = guard.computeBudget(4, mem36G, 14, 600L, 4)
    assertTrue(b1.threads == 14 && b2.threads == 7 && b3.threads == 5 && b4.threads == 4, "dynamic thread budgets mismatch: ${b1.threads}/${b2.threads}/${b3.threads}/${b4.threads}")
    assertTrue(b1.buildThreads == 4 && b2.buildThreads == 4 && b3.buildThreads == 4 && b4.buildThreads == 4, "lake build concurrency budgets mismatch: ${b1.buildThreads}/${b2.buildThreads}/${b3.buildThreads}/${b4.buildThreads}")
    assertTrue(b1.memoryHighBytes == b2.memoryHighBytes && b2.memoryHighBytes == b3.memoryHighBytes && b3.memoryHighBytes == b4.memoryHighBytes, "per-slot MemoryHigh must remain static")
    assertTrue(b1.memoryMaxBytes == b2.memoryMaxBytes && b2.memoryMaxBytes == b3.memoryMaxBytes && b3.memoryMaxBytes == b4.memoryMaxBytes, "elastic pool MemoryMax must remain static")
    assertTrue(b1.memoryMaxBytes > b1.memoryHighBytes && b1.memoryMaxBytes / 4 == b1.memoryHighBytes, "MemoryMax must equal usable pool (> perSlot MemoryHigh)")
    assertTrue(b1.formatMemorySummary() == "MemoryHigh=8.1 GiB, MemoryMax=32.4 GiB", "unexpected memory summary: ${b1.formatMemorySummary()}")
    val defaultBusy = guard.computeBudget(4, mem36G, 14, 600L)
    assertTrue(defaultBusy.threads == b4.threads && defaultBusy.buildThreads == b4.buildThreads, "default activeBusySlots must equal configuredSlots")

    val b27G = guard.computeBudget(4, 27L * 1024 * 1024 * 1024, 12, 600L, 1)
    assertTrue(b27G.threads == 10 && b27G.buildThreads == 3, "27GiB/4slots must cap lake build at 3 while keeping lean threads=10, got ${b27G.threads}/${b27G.buildThreads}")
    val b16G = guard.computeBudget(4, 16L * 1024 * 1024 * 1024, 8, 600L, 1)
    assertTrue(b16G.threads == 5 && b16G.buildThreads == 1, "16GiB/4slots must cap lake build at 1 while keeping lean threads=5, got ${b16G.threads}/${b16G.buildThreads}")

    val elasticArgs = CgroupGuard.buildSystemdRunCommand(
        unitName = "voirilean-test.service",
        budget = b1,
        workingDir = "/tmp/work",
        env = mapOf("LEAN_NUM_THREADS" to "4"),
        innerCommand = listOf("lake", "build"),
        useElasticSlice = true,
        maxCpuCores = 0,
    )
    assertTrue("--slice=${CgroupGuard.JOBS_SLICE_NAME}" in elasticArgs, "elastic systemd args must attach jobs slice: $elasticArgs")
    assertTrue("--property=MemoryHigh=${b1.memoryHighBytes}" in elasticArgs, "elastic systemd args must set MemoryHigh")
    assertTrue("--property=MemoryMax=${b1.memoryMaxBytes}" in elasticArgs, "elastic systemd args must set MemoryMax=usable")
    assertTrue("--property=MemorySwapMax=${CgroupGuard.JOB_SWAP_MAX_BYTES}" in elasticArgs, "elastic systemd args must set 2GiB MemorySwapMax")

    val fallbackArgs = CgroupGuard.buildSystemdRunCommand(
        unitName = "voirilean-test.service",
        budget = b1,
        workingDir = "/tmp/work",
        env = mapOf("LEAN_NUM_THREADS" to "4"),
        innerCommand = listOf("lake", "build"),
        useElasticSlice = false,
        maxCpuCores = 0,
    )
    assertTrue(fallbackArgs.none { it.startsWith("--slice=") } && fallbackArgs.none { it.startsWith("--property=MemoryHigh=") }, "fallback systemd args must omit slice and MemoryHigh: $fallbackArgs")
    assertTrue("--property=MemoryMax=${b1.memoryHighBytes}" in fallbackArgs, "fallback systemd args must set MemoryMax=perSlot")
    assertTrue("--property=MemorySwapMax=0" in fallbackArgs, "fallback systemd args must set MemorySwapMax=0")

    val pick0 = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 0, 0L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 0, 0L),
            JobDispatcher.Companion.WorkerLoadSnapshot("pc", 4, 0, 0L),
        )
    )
    assertTrue(pick0 == "ubuntu", "all idle -> largest capacity (ubuntu), got $pick0")

    val pick1 = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 1, 100L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 0, 50L),
            JobDispatcher.Companion.WorkerLoadSnapshot("pc", 4, 0, 10L),
        )
    )
    assertTrue(pick1 == "pc", "idle peer with older lastAssignedAtMs (pc), got $pick1")

    val pick2 = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 1, 100L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 0, 50L),
            JobDispatcher.Companion.WorkerLoadSnapshot("pc", 4, 1, 200L),
        )
    )
    assertTrue(pick2 == "mac", "last idle 4-slot node (mac), got $pick2")

    val pick3 = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 1, 100L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 1, 300L),
            JobDispatcher.Companion.WorkerLoadSnapshot("pc", 4, 1, 200L),
        )
    )
    assertTrue(pick3 == "ubuntu", "ubuntu at 6.25% must beat 25% nodes, got $pick3")

    val pick4 = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 4, 500L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 1, 300L),
            JobDispatcher.Companion.WorkerLoadSnapshot("pc", 4, 1, 200L),
        )
    )
    assertTrue(pick4 == "ubuntu", "at equal 25%, higher freeSlots (ubuntu) breaks tie, got $pick4")

    val pickNone = JobDispatcher.pickLeastLoadedWorkerId(
        listOf(
            JobDispatcher.Companion.WorkerLoadSnapshot("ubuntu", 16, 16, 100L),
            JobDispatcher.Companion.WorkerLoadSnapshot("mac", 4, 4, 50L),
        )
    )
    assertTrue(pickNone == null, "full workers must return null, got $pickNone")

    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.ACCEPTANCE, 3600L, 600L, 7200L) == 7200L, "ACCEPTANCE limit")
    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.REBUILD, 3600L, 600L, 7200L) == 7200L, "REBUILD limit")
    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.SPLIT_TYPECHECK, 3600L, 600L, 7200L) == 600L, "SPLIT_TYPECHECK limit")
    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.TERMINAL_TYPECHECK, 3600L, 600L, 7200L) == 600L, "TERMINAL_TYPECHECK limit")
    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.LEAN, 3600L, 600L, 7200L) == 3600L, "LEAN limit")
    assertTrue(JobDispatcher.runtimeLimitSeconds(JobKind.CHECK, 3600L, 600L, 7200L) == 3600L, "CHECK limit")
    println("[PASS] JobDispatcher active-slot proportional balancing, runtime limits & CgroupGuard dynamic thread partitioning")
}

private fun testWorkerHeartbeatTimeoutUnregisterAndClose() {
    val registry = WorkerRegistry()
    val nodeId = WorkerNodeId("11111111-2222-3333-4444-555555555555")
    val rec = sampleWorkerNode(nodeId, nodeName = "mac-test", cpuCores = 14)
    val emptyEnv = RuntimeEnvSnapshot(emptyList(), emptyList(), emptyMap(), emptyMap())
    val live1 = registry.registerLocal(rec, { _ -> }, emptyEnv)
    live1.lastHeartbeatAt = Instant.fromEpochSeconds(1000L, 0)

    assertTrue(WorkerRegistry.isOnline(rec, live1, 1045L), "worker within 45s heartbeat window must be online")
    assertTrue(!WorkerRegistry.isOnline(rec, live1, 1046L), "worker beyond 45s heartbeat window must be timed out")

    assertTrue(registry.unregister(nodeId, live1), "first CAS unregister of timed-out live1 must return true")
    assertTrue(!registry.unregister(nodeId, live1), "repeat unregister of already-removed live1 must return false")

    val live2 = registry.registerLocal(rec, { _ -> }, emptyEnv)
    assertTrue(!registry.unregister(nodeId, live1), "stale live1 CAS unregister must not remove newer live2")
    assertTrue(registry.listLive().size == 1 && registry.listLive()[0] === live2, "live2 must remain registered")

    // cancelJob must retain cancelling entry in trackedJobs until markJobFinished so selectWorker never re-dispatches to it
    val sentFrames = mutableListOf<WorkerFrame>()
    val live3 = registry.registerLocal(rec, { f -> sentFrames.add(f) }, emptyEnv)
    kotlinx.coroutines.runBlocking { registry.cancelJob(nodeId, "job-dup") }
    assertTrue(live3.trackedJobs["job-dup"]?.cancelling == true, "cancelJob must retain cancelling=true in trackedJobs")
    assertTrue(sentFrames.lastOrNull() is WorkerFrame.CentralJobCancel, "cancelJob must emit CentralJobCancel")
    registry.markJobFinished(nodeId, "job-dup")
    assertTrue(!live3.trackedJobs.containsKey("job-dup"), "markJobFinished must clear cancelled job slot")

    // WorkerEngine.tryReserveSlot must distinguish duplicate jobId from full slots
    val tmpDir = Files.createTempDirectory("vl-engine-slot-").toFile()
    try {
        val bc = BlobCache(File(tmpDir, "blobs"))
        val tm = ToolchainManager()
        val eng = WorkerEngine(bc, CgroupGuard(), SystemSampler(), dev.voirilyn.voirilean.worker.LeanExecutor(bc, BuildSeedCache(File(tmpDir, "cache")), tm, bc, dev.voirilyn.voirilean.worker.ProjectDependencyCache(File(tmpDir, "deps"))), tm)
        eng.configuredSlots = 4
        assertTrue(eng.tryReserveSlot("job-dup") == null, "first reservation of job-dup must succeed")
        assertTrue(eng.tryReserveSlot("job-dup") == WorkerEngine.REJECT_ALREADY_RUNNING, "duplicate job-dup must report REJECT_ALREADY_RUNNING, not All slots are busy")
        assertTrue(eng.tryReserveSlot("job-2") == null && eng.tryReserveSlot("job-3") == null && eng.tryReserveSlot("job-4") == null, "remaining 3 slots must be reservable")
        assertTrue(eng.tryReserveSlot("job-5") == "All slots are busy", "5th distinct job on 4-slot worker must report All slots are busy")
    } finally { FileUtils.deleteRecursivelySafe(tmpDir) }

    assertTrue(registry.unregister(nodeId, live3), "CAS unregister of active live3 must return true")
    assertTrue(registry.listLive().isEmpty(), "registry must be empty after live3 unregister")
    println("[PASS] WorkerRegistry heartbeat timeout, cancel tracking & WorkerEngine duplicate-job slot guard")
}

private fun testCrossWorkerIncrementalArtifactSync() {
    val m1 = mapOf(
        "lean-toolchain" to FileEntry("1".repeat(64), 24L),
        "lakefile.toml" to FileEntry("2".repeat(64), 100L),
        "lake-manifest.json" to FileEntry("3".repeat(64), 200L),
    )
    val m2 = m1 + ("lakefile.toml" to FileEntry("4".repeat(64), 100L))
    val pk1 = BuildArtifactLayout.portableCompatibilityKey(m1, "env-abc")
    assertTrue(pk1 == BuildArtifactLayout.portableCompatibilityKey(m1, "env-abc"), "portableCompatibilityKey deterministic")
    assertTrue(pk1 != BuildArtifactLayout.portableCompatibilityKey(m2, "env-abc"), "lakefile change alters portableCompatibilityKey")
    assertTrue(pk1 != BuildArtifactLayout.portableCompatibilityKey(m1, "env-xyz"), "runtimeEnvHash change alters portableCompatibilityKey")

    assertTrue(BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/Impl/A.olean"), "4.16 lib olean valid")
    assertTrue(BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/lean/Impl/A.olean.hash"), "4.17+ lib/lean olean.hash valid")
    assertTrue(BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/Impl/A.trace"), "lib trace valid")
    assertTrue(BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "ir/Impl/A.c"), "ir .c valid")
    assertTrue(BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "ir/Impl/A.c.hash"), "ir .c.hash valid")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "ir/Impl/A.c.o"), "native .c.o rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/libImpl.a"), "native .a rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "bin/app"), "bin/ rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "../escape.olean"), "path traversal rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/Impl/AB.olean"), "prefix collision rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/Impl/A/B.olean"), "subdir module rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "ir/Impl/A.olean"), "olean under ir/ rejected")
    assertTrue(!BuildArtifactLayout.isValidPortableArtifactPath("src/Impl/A.lean", "lib/Impl/A.c"), ".c under lib/ rejected")

    // 3. ArtifactBatchCodec standard ZIP round-trip, compression, chunking & security/zip-bomb guards
    val bA = "olean-payload-A".toByteArray(StandardCharsets.UTF_8)
    val bB = "trace-payload-B".toByteArray(StandardCharsets.UTF_8)
    val shaA = FileUtils.sha256Hex(bA)
    val shaB = FileUtils.sha256Hex(bB)
    val encoded = ArtifactBatchCodec.encode(listOf(shaA to bA, shaB to bB))
    assertTrue(encoded.size >= 4 && encoded[0] == 'P'.code.toByte() && encoded[1] == 'K'.code.toByte(), "encoded batch must be standard ZIP")
    val decoded = ArtifactBatchCodec.decode(encoded)
    assertTrue(decoded.size == 2, "batch decode count mismatch")
    assertTrue(decoded[0].first == shaA && decoded[0].second.contentEquals(bA), "batch item 0 mismatch")
    assertTrue(decoded[1].first == shaB && decoded[1].second.contentEquals(bB), "batch item 1 mismatch")

    // Empty batch ZIP round-trip
    val emptyEncoded = ArtifactBatchCodec.encode(emptyList())
    assertTrue(ArtifactBatchCodec.decode(emptyEncoded).isEmpty(), "empty ZIP batch must round-trip")

    val repetitive = ByteArray(65536) { 'L'.code.toByte() }
    val repSha = FileUtils.sha256Hex(repetitive)
    val repEncoded = ArtifactBatchCodec.encode(listOf(repSha to repetitive))
    assertTrue(repEncoded.size < 4096, "ZIP must compress repetitive 64 KiB blob (<4096B), got ${repEncoded.size}")
    val repDecoded = ArtifactBatchCodec.decode(repEncoded)
    assertTrue(repDecoded.size == 1 && repDecoded[0].first == repSha && repDecoded[0].second.contentEquals(repetitive), "repetitive ZIP round-trip")

    assertThrows<IllegalArgumentException>("truncated ZIP artifact batch must be rejected") {
        ArtifactBatchCodec.decode(repEncoded.copyOf(maxOf(5, repEncoded.size - 6)))
    }
    assertThrows<IllegalArgumentException>("oversized decompressed payload must be rejected by maxTotalPayloadBytes") {
        ArtifactBatchCodec.decode(repEncoded, 512, 1024L)
    }
    assertThrows<IllegalArgumentException>("non-ZIP header must be rejected") {
        ArtifactBatchCodec.decode("BADM0000".toByteArray(StandardCharsets.UTF_8))
    }

    // Traversal / invalid entry name in crafted ZIP must be rejected
    val evilZipBytes = ByteArrayOutputStream().apply {
        ZipOutputStream(this).use { zos ->
            zos.putNextEntry(ZipEntry("../$shaA"))
            zos.write(bA)
            zos.closeEntry()
        }
    }.toByteArray()
    assertThrows<IllegalArgumentException>("ZIP entry with path traversal must be rejected") {
        ArtifactBatchCodec.decode(evilZipBytes)
    }

    val chunks = ArtifactBatchCodec.chunkHashesBySize(listOf(shaA to 6L, shaB to 6L, shaA to 6L), 10, 10L)
    assertTrue(chunks.size == 2 && chunks[0].size == 1 && chunks[1].size == 1, "chunkHashesBySize must deduplicate and split: $chunks")

    // 4. BuildArtifactStore TCB validation, promotion fencing, persistence & GC
    val tmpRoot = Files.createTempDirectory("vl-unit-artifact-sync")
    try {
        val storeDir = tmpRoot.resolve("central-artifacts").toFile()
        val store = BuildArtifactStore(storeDir)

        val olean1 = "fake-olean-1".toByteArray(StandardCharsets.UTF_8)
        val trace1 = """{"depHash":"1"}""".toByteArray(StandardCharsets.UTF_8)
        val olean1Sha = FileUtils.sha256Hex(olean1)
        val trace1Sha = FileUtils.sha256Hex(trace1)
        val srcSha1 = "a".repeat(64)
        val refs1 = listOf(
            ArtifactFileRef("lib/Specs/Basic.olean", olean1Sha, olean1.size.toLong()),
            ArtifactFileRef("lib/Specs/Basic.trace", trace1Sha, trace1.size.toLong()),
        )
        val bh1 = BuildArtifactLayout.computeBundleHash(srcSha1, refs1)
        val bundle1 = ModuleArtifactBundle("src/Specs/Basic.lean", srcSha1, bh1, refs1)
        val jobManifest = mapOf(
            "lean-toolchain" to FileEntry("1".repeat(64), 24L),
            "lakefile.toml" to FileEntry("2".repeat(64), 100L),
            "src/Specs/Basic.lean" to FileEntry(srcSha1, 42L),
        )
        val compat = BuildArtifactLayout.portableCompatibilityKey(jobManifest, "env-1")
        val projA = ProjectId("proj-a")
        val projB = ProjectId("proj-b")

        assertThrows<IllegalArgumentException>("staging must reject missing blobs") {
            store.stageJobArtifacts("job-1", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to bundle1)), 1024L * 1024)
        }

        store.putVerifiedBlobs(listOf(olean1Sha to olean1, trace1Sha to trace1), 1024L * 1024)

        assertThrows<IllegalArgumentException>("staging must reject mismatched sourceSha256") {
            val wrongSrc = "b".repeat(64)
            val wrongBundle = ModuleArtifactBundle("src/Specs/Basic.lean", wrongSrc, BuildArtifactLayout.computeBundleHash(wrongSrc, refs1), refs1)
            store.stageJobArtifacts("job-1", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to wrongBundle)), 1024L * 1024)
        }

        store.stageJobArtifacts("job-1", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to bundle1)), 1024L * 1024)
        assertTrue(store.getActiveManifest(projA, 1024L * 1024) == null, "staged artifacts must not become active before promotion")
        assertTrue(!store.promoteStagedArtifacts(JobId("job-1"), 2, 5L), "promotion with wrong attempt must fail")

        store.stageJobArtifacts("job-2", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to bundle1)), 1024L * 1024)
        assertTrue(store.promoteStagedArtifacts(JobId("job-2"), 1, 5L), "valid promotion must succeed")
        val active = store.getActiveManifest(projA, 1024L * 1024)
        assertTrue(active != null && active.leanRevisionSeq == 5L && active.modules.size == 1, "active manifest must reflect promoted rev #5")

        // 4a-0. Delta staging (baseLeanRevisionSeq) + incremental scanBuildDir (reuse, builtPaths & mtime rescan)
        val olean2 = "fake-olean-2".toByteArray(StandardCharsets.UTF_8); val trace2 = """{"depHash":"2"}""".toByteArray(StandardCharsets.UTF_8)
        val olean2Sha = FileUtils.sha256Hex(olean2); val trace2Sha = FileUtils.sha256Hex(trace2); val deltaSrcSha = "c".repeat(64)
        val refs2 = listOf(ArtifactFileRef("lib/Impl/New.olean", olean2Sha, olean2.size.toLong()), ArtifactFileRef("lib/Impl/New.trace", trace2Sha, trace2.size.toLong()))
        val bundle2 = ModuleArtifactBundle("src/Impl/New.lean", deltaSrcSha, BuildArtifactLayout.computeBundleHash(deltaSrcSha, refs2), refs2)
        store.putVerifiedBlobs(listOf(olean2Sha to olean2, trace2Sha to trace2), 1024L * 1024)
        val jobManifest2 = jobManifest + ("src/Impl/New.lean" to FileEntry(deltaSrcSha, 18L))
        assertThrows<IllegalArgumentException>("delta stage must reject mismatched baseLeanRevisionSeq") {
            store.stageJobArtifacts("job-bad-base", 1, projA, jobManifest2, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Impl/New.lean" to bundle2), baseLeanRevisionSeq = 99L), 1024L * 1024)
        }
        store.stageJobArtifacts("job-delta", 1, projA, jobManifest2, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Impl/New.lean" to bundle2), baseLeanRevisionSeq = 5L), 1024L * 1024)
        assertTrue(store.promoteStagedArtifacts(JobId("job-delta"), 1, 6L), "delta stage promotion must succeed")
        val active6 = store.getActiveManifest(projA, 1024L * 1024)
        assertTrue(active6 != null && active6.leanRevisionSeq == 6L && active6.modules.keys == setOf("src/Specs/Basic.lean", "src/Impl/New.lean"), "delta promoted manifest must preserve base + new modules")

        val fakeBuild = tmpRoot.resolve("inc-scan-build").toFile()
        val f1o = File(fakeBuild, "lib/Specs/Basic.olean").apply { parentFile.mkdirs(); writeBytes(olean1); setLastModified(1_000_000L) }
        File(fakeBuild, "lib/Specs/Basic.trace").apply { writeBytes(trace1); setLastModified(1_000_000L) }
        val f2o = File(fakeBuild, "lib/Impl/New.olean").apply { parentFile.mkdirs(); writeBytes(olean2); setLastModified(5_000_000L) }
        File(fakeBuild, "lib/Impl/New.trace").apply { writeBytes(trace2); setLastModified(5_000_000L) }
        val scanInputs = mapOf("src/Specs/Basic.lean" to srcSha1, "src/Impl/New.lean" to deltaSrcSha)
        val incScan = BuildArtifactLayout.scanBuildDir(fakeBuild, scanInputs, reusableBase = active6!!.modules, forceRescanPaths = emptySet(), buildStartMs = 3_000_000L)
        assertTrue(incScan["src/Specs/Basic.lean"]?.filesByRelPath?.isEmpty() == true && incScan["src/Specs/Basic.lean"]?.bundle == bundle1, "unchanged old-mtime module must be reused without hashing")
        assertTrue(incScan["src/Impl/New.lean"]?.filesByRelPath?.size == 2 && incScan["src/Impl/New.lean"]?.bundle == bundle2, "newer-mtime module must trigger targeted rescan")
        val forcedScan = BuildArtifactLayout.scanBuildDir(fakeBuild, scanInputs, reusableBase = active6.modules, forceRescanPaths = setOf("src/Specs/Basic.lean"), buildStartMs = 3_000_000L)
        assertTrue(forcedScan["src/Specs/Basic.lean"]?.filesByRelPath?.size == 2 && f1o.isFile && f2o.isFile, "builtPaths must force rescan even when mtime is old")

        store.stageJobArtifacts("job-stale", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to bundle1)), 1024L * 1024)
        assertTrue(!store.promoteStagedArtifacts(JobId("job-stale"), 1, 4L), "monotonic fence must reject older leanRevisionSeq")

        val reloaded = BuildArtifactStore(storeDir)
        val reloadedActive = reloaded.getActiveManifest(projA, 1024L * 1024)
        assertTrue(reloadedActive != null && reloadedActive.leanRevisionSeq == 6L && "src/Specs/Basic.lean" in reloadedActive.modules && "src/Impl/New.lean" in reloadedActive.modules, "reloaded BuildArtifactStore must restore delta-promoted active manifest")

        val orphanBytes = "orphan-blob".toByteArray(StandardCharsets.UTF_8)
        val orphanSha = FileUtils.sha256Hex(orphanBytes)
        reloaded.putVerifiedBlobs(listOf(orphanSha to orphanBytes), 1024L * 1024)
        val removedOrphan = reloaded.gcUnreferencedAndEnforceCap(1024L * 1024, 0L)
        assertTrue(removedOrphan == 1 && !reloaded.hasBlob(orphanSha) && reloaded.hasBlob(olean1Sha), "GC must delete only unreferenced blobs, removed=$removedOrphan")
        val removedCap = reloaded.gcUnreferencedAndEnforceCap(1L, 0L)
        assertTrue(removedCap == 4 && reloaded.getActiveManifest(projA, 1024L * 1024) == null, "GC cap enforcement must evict project index and delete its blobs, removed=$removedCap")

        // 4a-2. In-flight upload GC protection & filterMissingBlobsForJob deduplication/pinning
        val inFlightBytes = "in-flight-upload-blob".toByteArray(StandardCharsets.UTF_8)
        val inFlightSha = FileUtils.sha256Hex(inFlightBytes)
        val missingSha = "e".repeat(64)
        reloaded.putVerifiedBlobs(listOf(inFlightSha to inFlightBytes), 1024L * 1024, "job-inflight")
        assertTrue(reloaded.gcUnreferencedAndEnforceCap(1024L * 1024, 0L) == 0 && reloaded.hasBlob(inFlightSha), "GC must protect in-flight uploaded blobs")
        val missingResult = reloaded.filterMissingBlobsForJob("job-inflight-2", listOf(inFlightSha, missingSha, inFlightSha), 1024L * 1024)
        assertTrue(missingResult == listOf(missingSha), "filterMissingBlobsForJob mismatch: $missingResult")
        reloaded.discardStagedArtifacts("job-inflight")
        assertTrue(reloaded.gcUnreferencedAndEnforceCap(1024L * 1024, 0L) == 0 && reloaded.hasBlob(inFlightSha), "pinned blob must survive after first job discard")
        reloaded.discardStagedArtifacts("job-inflight-2")
        assertTrue(reloaded.gcUnreferencedAndEnforceCap(1024L * 1024, 0L) == 1 && !reloaded.hasBlob(inFlightSha), "unreferenced blob must be reclaimed after all jobs discard")

        // 4b. Retired-blob 15-minute grace window on manifest promotion
        val graceStore = BuildArtifactStore(tmpRoot.resolve("grace-store").toFile())
        val oldOlean = "old-olean-v5".toByteArray(StandardCharsets.UTF_8)
        val oldTrace = """{"old":5}""".toByteArray(StandardCharsets.UTF_8)
        val oldOleanSha = FileUtils.sha256Hex(oldOlean)
        val oldTraceSha = FileUtils.sha256Hex(oldTrace)
        val oldRefs = listOf(ArtifactFileRef("lib/Specs/Basic.olean", oldOleanSha, oldOlean.size.toLong()), ArtifactFileRef("lib/Specs/Basic.trace", oldTraceSha, oldTrace.size.toLong()))
        val oldBundle = ModuleArtifactBundle("src/Specs/Basic.lean", srcSha1, BuildArtifactLayout.computeBundleHash(srcSha1, oldRefs), oldRefs)
        graceStore.putVerifiedBlobs(listOf(oldOleanSha to oldOlean, oldTraceSha to oldTrace), 1024L * 1024)
        graceStore.stageJobArtifacts("job-v5", 1, projA, jobManifest, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to oldBundle)), 1024L * 1024)
        assertTrue(graceStore.promoteStagedArtifacts(JobId("job-v5"), 1, 5L), "promote leanRev #5 must succeed")

        val newOlean = "new-olean-v6".toByteArray(StandardCharsets.UTF_8)
        val newTrace = """{"new":6}""".toByteArray(StandardCharsets.UTF_8)
        val newOleanSha = FileUtils.sha256Hex(newOlean)
        val newTraceSha = FileUtils.sha256Hex(newTrace)
        val srcSha2 = "d".repeat(64)
        val jobManifestV6 = jobManifest + ("src/Specs/Basic.lean" to FileEntry(srcSha2, 45L))
        val newRefs = listOf(ArtifactFileRef("lib/Specs/Basic.olean", newOleanSha, newOlean.size.toLong()), ArtifactFileRef("lib/Specs/Basic.trace", newTraceSha, newTrace.size.toLong()))
        val newBundle = ModuleArtifactBundle("src/Specs/Basic.lean", srcSha2, BuildArtifactLayout.computeBundleHash(srcSha2, newRefs), newRefs)
        graceStore.putVerifiedBlobs(listOf(newOleanSha to newOlean, newTraceSha to newTrace), 1024L * 1024)
        graceStore.stageJobArtifacts("job-v6", 1, projA, jobManifestV6, compat, VerifiedArtifactStageRequest(1, compat, mapOf("src/Specs/Basic.lean" to newBundle)), 1024L * 1024)
        assertTrue(graceStore.promoteStagedArtifacts(JobId("job-v6"), 1, 6L), "promote leanRev #6 must succeed")

        assertTrue(graceStore.isBlobReferencedByProject(projA, oldOleanSha), "retired #5 blob authorized during grace window")
        assertTrue(graceStore.isBlobReferencedByProject(projA, newOleanSha), "active #6 blob authorized")
        assertTrue(!graceStore.isBlobReferencedByProject(projB, oldOleanSha), "retired #5 blob denied for proj-b")
        assertTrue(graceStore.gcUnreferencedAndEnforceCap(1024L * 1024, BuildArtifactStore.RETIRED_BLOB_GRACE_MS) == 0 && graceStore.hasBlob(oldOleanSha), "GC during grace keeps retired blobs")
        assertTrue(graceStore.gcUnreferencedAndEnforceCap(1024L * 1024, 0L) == 2 && !graceStore.hasBlob(oldOleanSha) && graceStore.hasBlob(newOleanSha) && !graceStore.isBlobReferencedByProject(projA, oldOleanSha), "GC graceMs=0 reclaims retired blobs")

        // 4c. WorkerWsClient transient HTTP retry classification
        assertTrue(WorkerWsClient.isTransientHttpFailure(EOFException("Not enough data available")), "EOFException transient")
        assertTrue(WorkerWsClient.isTransientHttpFailure(EOFException("Failed to parse HTTP response: the server prematurely closed the connection")), "prematurely closed transient")
        assertTrue(WorkerWsClient.isTransientHttpFailure(IllegalStateException("Content-Length mismatch: expected 7970332 bytes, but received 4399792 bytes")), "Content-Length mismatch transient")
        assertTrue(WorkerWsClient.isTransientHttpFailure(IOException("Connection reset by peer")), "IOException transient")
        assertTrue(WorkerWsClient.isTransientHttpStatus(502) && WorkerWsClient.isTransientHttpStatus(503) && WorkerWsClient.isTransientHttpStatus(504), "502/503/504 transient")
        assertTrue(!WorkerWsClient.isTransientHttpFailure(IllegalStateException("HTTP 403 fetching artifact blob batch")), "403 not transient")
        assertTrue(!WorkerWsClient.isTransientHttpFailure(CancellationException("cancelled")), "CancellationException not transient")
        assertTrue(!WorkerWsClient.isTransientHttpStatus(400) && !WorkerWsClient.isTransientHttpStatus(403) && !WorkerWsClient.isTransientHttpStatus(404), "400/403/404 not transient")

        // 5. Real Lake 4.16 cross-workspace replay & incremental delta test (when test/toolchain is present)
        val repoRoot = Paths.get(System.getProperty("voirilean.repoRoot", "..")).toAbsolutePath().normalize()
        val tcRoot = repoRoot.resolve("test/toolchain").toFile()
        val lakeExe = if (tcRoot.isDirectory) {
            tcRoot.listFiles { f -> f.isDirectory && f.name.startsWith("lean-4.16.0-") }
                ?.firstNotNullOfOrNull { File(it, "bin/lake").takeIf { c -> c.isFile && c.canExecute() } }
        } else null
        if (lakeExe != null) {
            val nodeA = tmpRoot.resolve("lake-node-a").toFile()
            val nodeB = tmpRoot.resolve("lake-node-b").toFile()
            val realStoreDir = tmpRoot.resolve("lake-central-store").toFile()
            assertTrue(File(nodeA, "src/Specs").mkdirs() && File(nodeA, "src/Impl").mkdirs(), "mkdir nodeA")

            val lakefile = """
                name = "cache_sync_demo"
                version = "0.1.0"
                [[lean_lib]]
                name = "Specs"
                srcDir = "src"
                [[lean_lib]]
                name = "Targets"
                srcDir = "src"
                [[lean_lib]]
                name = "Impl"
                srcDir = "src"
                [[lean_lib]]
                name = "Main"
                srcDir = "src"
            """.trimIndent() + "\n"
            val v1Sources = linkedMapOf(
                "lean-toolchain" to "leanprover/lean4:v4.16.0\n",
                "lakefile.toml" to lakefile,
                "src/Specs/Basic.lean" to "def baseVal : Nat := 42\n",
            )
            for (i in 1..4) {
                v1Sources["src/Impl/L$i.lean"] = "import Specs.Basic\ntheorem l${i}_ok : baseVal + $i = ${42 + i} := rfl\n"
            }
            v1Sources["src/Main.lean"] = "import Specs.Basic\nimport Impl.L1\nimport Impl.L2\nimport Impl.L3\nimport Impl.L4\n"

            val v1Manifest = linkedMapOf<String, FileEntry>()
            val v1Inputs = linkedMapOf<String, String>()
            for ((path, content) in v1Sources) {
                val bytes = content.toByteArray(StandardCharsets.UTF_8)
                val sha = FileUtils.sha256Hex(bytes)
                v1Manifest[path] = FileEntry(sha, bytes.size.toLong())
                v1Inputs[path] = sha
                for (dir in listOf(nodeA, nodeB)) {
                    File(dir, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
                }
            }

            fun runLake(dir: File, vararg args: String): String {
                val pb = ProcessBuilder(lakeExe.absolutePath, *args).apply {
                    directory(dir)
                    environment()["ELAN_HOME"] = ""
                    redirectErrorStream(true)
                }
                val proc = pb.start()
                val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
                assertTrue(proc.waitFor() == 0, "Lake ${args.joinToString(" ")} in ${dir.name} failed: $out")
                return out
            }

            runLake(nodeA, "build", "Main")
            val scanV1 = BuildArtifactLayout.scanBuildDir(File(nodeA, ".lake/build"), v1Inputs)
            assertTrue(scanV1.size == 6, "expected 6 portable module bundles in scanV1, got ${scanV1.size}")
            val realStore = BuildArtifactStore(realStoreDir)
            val v1Blobs = mutableListOf<Pair<String, ByteArray>>()
            val v1Bundles = linkedMapOf<String, ModuleArtifactBundle>()
            for (ms in scanV1.values) {
                v1Bundles[ms.bundle.srcPath] = ms.bundle
                for (ref in ms.bundle.files) {
                    v1Blobs += ref.sha256 to ms.filesByRelPath.getValue(ref.relBuildPath).readBytes()
                }
            }
            val v1Compat = BuildArtifactLayout.portableCompatibilityKey(v1Manifest, "env-real")
            val syncDemoId = ProjectId("cache-sync-demo")
            realStore.putVerifiedBlobs(v1Blobs, 128L * 1024 * 1024)
            realStore.stageJobArtifacts("job-real-1", 1, syncDemoId, v1Manifest, v1Compat, VerifiedArtifactStageRequest(1, v1Compat, v1Bundles), 128L * 1024 * 1024)
            assertTrue(realStore.promoteStagedArtifacts(JobId("job-real-1"), 1, 1L), "promote real v1 failed")

            val pulled = realStore.getActiveManifest(syncDemoId, 128L * 1024 * 1024)
            assertTrue(pulled != null && pulled.modules.size == 6, "cold nodeB must see 6 modules")
            val buildB = File(nodeB, ".lake/build")
            for (b in pulled!!.modules.values) {
                for (ref in b.files) {
                    val dst = FileUtils.resolveSafePath(buildB, ref.relBuildPath, false)
                    dst.parentFile.mkdirs()
                    dst.writeBytes(realStore.readBlobOrNull(ref.sha256)!!)
                }
                assertTrue(BuildArtifactLayout.isBundleAlreadyMaterialized(buildB, b), "materialized bundle intact: ${b.srcPath}")
            }
            val outB = runLake(nodeB, "build", "Main", "-v")
            assertTrue("Replayed Specs.Basic" in outB && "Replayed Impl.L1" in outB && "Replayed Impl.L4" in outB && "Built Specs.Basic" !in outB, "cold nodeB must replay without recompiling: $outB")

            val v2Sources = LinkedHashMap(v1Sources)
            v2Sources["src/Impl/L4.lean"] = "import Specs.Basic\ntheorem l4_ok : baseVal + 40 = 82 := rfl\n"
            v2Sources["src/Impl/L5.lean"] = "import Specs.Basic\ntheorem l5_ok : baseVal + 5 = 47 := rfl\n"
            v2Sources["src/Main.lean"] = v1Sources.getValue("src/Main.lean") + "import Impl.L5\n"
            val v2Inputs = linkedMapOf<String, String>()
            for ((path, content) in v2Sources) {
                val bytes = content.toByteArray(StandardCharsets.UTF_8)
                v2Inputs[path] = FileUtils.sha256Hex(bytes)
                File(nodeA, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
            }
            runLake(nodeA, "build", "Main")
            val scanV2 = BuildArtifactLayout.scanBuildDir(File(nodeA, ".lake/build"), v2Inputs)
            val changedModPaths = TreeSet<String>()
            for (ms in scanV2.values) {
                val prev = pulled.modules[ms.bundle.srcPath]
                if (prev == null || prev.bundleHash != ms.bundle.bundleHash) {
                    changedModPaths += ms.bundle.srcPath
                }
            }
            assertTrue(changedModPaths == setOf("src/Impl/L4.lean", "src/Impl/L5.lean", "src/Main.lean"), "v2 delta mismatch: $changedModPaths")
        }
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot.toFile())
    }
    println("[PASS] Cross-worker incremental artifact sync (layout whitelist, ZIP batch codec, BuildArtifactStore TCB/GC, real Lake replay & delta)")
}

private fun testWorkerSelfUpdateAndLauncherGuard() {
    assertTrue(!WorkerSelfUpdate.isLaunchedByWrapperScript(emptyMap()), "missing VOIRILEAN_WORKER_LAUNCHER must be rejected")
    assertTrue(!WorkerSelfUpdate.isLaunchedByWrapperScript(mapOf("VOIRILEAN_WORKER_LAUNCHER" to "0")), "VOIRILEAN_WORKER_LAUNCHER=0 must be rejected")
    assertTrue(WorkerSelfUpdate.isLaunchedByWrapperScript(mapOf("VOIRILEAN_WORKER_LAUNCHER" to "1")), "VOIRILEAN_WORKER_LAUNCHER=1 must be accepted")

    val tmpRoot = Files.createTempDirectory("vl-unit-self-update-")
    try {
        val realJar = System.getProperty("voirilean.fatJar")
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: Paths.get("build/libs/voirilean.jar").toAbsolutePath().toFile()
        assertTrue(realJar.isFile, "Built voirilean.jar must exist for subprocess self-update verification: $realJar")
        val javaBin = WorkerSelfUpdate.resolveCurrentJavaBinary()

        val okOutcome = WorkerSelfUpdate.verifyStagedJarBootable(realJar, javaBin, 30L)
        assertTrue(okOutcome.ok && WorkerSelfUpdate.VERIFY_JAR_OK_TOKEN in okOutcome.output, "Real JAR must pass -verifyJar: $okOutcome")

        val badJar = tmpRoot.resolve("corrupted.jar").toFile().apply { writeText("not-a-valid-jar-payload") }
        assertTrue(!WorkerSelfUpdate.verifyStagedJarBootable(badJar, javaBin, 15L).ok, "Corrupted JAR must fail -verifyJar")

        val bareWorkDir = Files.createDirectories(tmpRoot.resolve("bare-worker"))
        val pbBare = ProcessBuilder(javaBin, "-jar", realJar.absolutePath, "worker", "-workDir=$bareWorkDir").apply {
            environment().remove(WorkerSelfUpdate.WORKER_LAUNCHER_ENV)
            redirectErrorStream(true)
        }
        val bareProc = pbBare.start()
        val bareOut = bareProc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
        assertTrue(bareProc.waitFor(20, TimeUnit.SECONDS), "Bare worker check timed out")
        assertTrue(bareProc.exitValue() == 1, "Bare worker without launcher env must exit 1, got ${bareProc.exitValue()}: $bareOut")
        assertTrue(WorkerSelfUpdate.WORKER_LAUNCHER_ENV in bareOut, "Bare worker rejection must mention VOIRILEAN_WORKER_LAUNCHER: $bareOut")
        assertTrue(!bareWorkDir.resolve("worker.yaml").toFile().exists(), "Rejected bare worker must exit before creating worker.yaml")

        val os = System.getProperty("os.name", "").lowercase(Locale.ROOT)
        if ("win" !in os) {
            val bundleDir = Files.createDirectories(tmpRoot.resolve("script-loop-test"))
            val v1Bytes = "v1-old-jar-payload".toByteArray(StandardCharsets.UTF_8)
            val fakeJar = tmpRoot.resolve("seed-v1.jar").toFile().apply { writeBytes(v1Bytes) }
            val crc32 = CRC32().apply { update(v1Bytes) }.value

            val zipOut = tmpRoot.resolve("jar-only-loop.zip").toFile()
            FileOutputStream(zipOut).use { fos ->
                WorkerBundleService.streamBundleDirect(
                    fakeJar, crc32, null, WorkerBundlePlatform.JAR_ONLY,
                    "ws://127.0.0.1:8080/ws/worker", "vlw_testtoken_loop", "loop-node", fos,
                )
            }
            ZipFile.builder().setFile(zipOut).get().use { zf ->
                val shBytes = zf.getInputStream(zf.getEntry("start.sh")).readAllBytes()
                Files.write(bundleDir.resolve("start.sh"), shBytes)
                bundleDir.resolve("start.sh").toFile().setExecutable(true)
            }
            Files.write(bundleDir.resolve("voirilean.jar"), v1Bytes)
            Files.writeString(bundleDir.resolve("worker.yaml"), "configVersion: 1\n", StandardCharsets.UTF_8)

            val mockJava = bundleDir.resolve("jre/bin/java")
            Files.createDirectories(mockJava.parent)
            Files.writeString(
                mockJava,
                """
                #!/usr/bin/env bash
                set -euo pipefail
                if [ "${'$'}{VOIRILEAN_WORKER_LAUNCHER:-}" != "1" ]; then
                  echo 'MISSING_LAUNCHER_ENV' >&2
                  exit 99
                fi
                CUR="${'$'}(cat "${'$'}VOIRILEAN_WORKER_JAR")"
                if [ "${'$'}CUR" = "v1-old-jar-payload" ]; then
                  printf 'v2-new-jar-payload' > "${'$'}(dirname "${'$'}VOIRILEAN_WORKER_JAR")/voirilean.jar.new"
                  exit 75
                elif [ "${'$'}CUR" = "v2-new-jar-payload" ]; then
                  printf 'SWAP_OK' > "${'$'}(dirname "${'$'}VOIRILEAN_WORKER_JAR")/swap-verified.txt"
                  exit 0
                else
                  echo "UNEXPECTED_JAR_CONTENT=${'$'}CUR" >&2
                  exit 98
                fi
                """.trimIndent() + "\n",
                StandardCharsets.UTF_8,
            )
            mockJava.toFile().setExecutable(true)

            val pbLoop = ProcessBuilder("bash", bundleDir.resolve("start.sh").toString()).apply {
                directory(bundleDir.toFile())
                redirectErrorStream(true)
            }
            val loopProc = pbLoop.start()
            val loopOut = loopProc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue(loopProc.waitFor(15, TimeUnit.SECONDS), "start.sh loop test timed out: $loopOut")
            assertTrue(loopProc.exitValue() == 0, "start.sh loop must exit 0 after v1->v2 swap, got ${loopProc.exitValue()}: $loopOut")
            assertTrue(Files.readString(bundleDir.resolve("voirilean.jar")) == "v2-new-jar-payload", "voirilean.jar must be replaced with v2")
            assertTrue(Files.readString(bundleDir.resolve("voirilean.jar.bak")) == "v1-old-jar-payload", "voirilean.jar.bak must hold v1")
            assertTrue(!bundleDir.resolve("voirilean.jar.new").toFile().exists(), "voirilean.jar.new must be moved away")
            assertTrue(Files.readString(bundleDir.resolve("swap-verified.txt")) == "SWAP_OK", "second JVM run must execute with v2")
        }

        val marker = tmpRoot.resolve(".last-self-update.txt").toFile()
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val t0 = 1_700_000_000_000L
        assertTrue(!WorkerSelfUpdate.isRecentDuplicateUpdateAttempt(marker, shaA, t0), "empty marker")
        WorkerSelfUpdate.recordUpdateAttempt(marker, shaA, t0)
        assertTrue(WorkerSelfUpdate.isRecentDuplicateUpdateAttempt(marker, shaA, t0 + 10_000L), "same SHA within 60s")
        assertTrue(!WorkerSelfUpdate.isRecentDuplicateUpdateAttempt(marker, shaB, t0 + 10_000L), "different SHA within 60s")
        assertTrue(!WorkerSelfUpdate.isRecentDuplicateUpdateAttempt(marker, shaA, t0 + 61_000L), "same SHA after 60s")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot.toFile())
    }
    println("[PASS] WorkerSelfUpdate (launcher env gate, -verifyJar anti-bricking check, start.sh exit 75 swap loop & 60s loop guard)")
}

private fun testSharedDocsPolicyAndLiteratureSkill() {
    val sharedRoot = ProjectDocsService.AGENT_SHARED_DOCS_ROOT
    assertTrue(sharedRoot == "docs/shared", "AGENT_SHARED_DOCS_ROOT must be docs/shared")

    assertTrue(ProjectDocsService.normalizeDocsPath("papers/Kuznetsov.pdf", sharedRoot) == "docs/shared/papers/Kuznetsov.pdf", "relative under shared")
    assertTrue(ProjectDocsService.normalizeDocsPath("docs/shared/notes/a.md", sharedRoot) == "docs/shared/notes/a.md", "explicit shared")

    val adminDocErr = assertThrows<CallFinish>("writing docs/admin-paper.pdf under shared scope must fail with 403") {
        ProjectDocsService.normalizeDocsPath("docs/admin-paper.pdf", sharedRoot)
    }
    assertTrue(adminDocErr.message?.contains("403") == true, "expected 403: ${adminDocErr.message}")

    val docsRootErr = assertThrows<CallFinish>("writing docs root under shared scope must fail with 403") {
        ProjectDocsService.normalizeDocsPath("docs", sharedRoot)
    }
    assertTrue(docsRootErr.message?.contains("403") == true, "expected 403: ${docsRootErr.message}")

    assertThrows<CallFinish>("docs/shared itself must not be accepted as a file path") {
        ProjectDocsService.normalizeDocsPath("docs/shared", sharedRoot)
    }
    val travRejected = runCatching { ProjectDocsService.normalizeDocsPath("docs/shared/../admin.pdf", sharedRoot) }
        .exceptionOrNull()?.let { it is IllegalArgumentException || it is CallFinish } == true
    assertTrue(travRejected, "path traversal out of docs/shared/ must be rejected")

    assertTrue(ProjectDocsService.normalizeDocsDir(null, sharedRoot) == "docs/shared", "null dir")
    assertTrue(ProjectDocsService.normalizeDocsDir("", sharedRoot) == "docs/shared", "blank dir")
    assertTrue(ProjectDocsService.normalizeDocsDir(".", sharedRoot) == "docs/shared", "dot dir")
    assertTrue(ProjectDocsService.normalizeDocsDir("docs/shared", sharedRoot) == "docs/shared", "docs/shared dir")
    assertTrue(ProjectDocsService.normalizeDocsDir("papers", sharedRoot) == "docs/shared/papers", "relative subdir")

    for (forbiddenDir in listOf("docs", "docs/other", "docs/shared_evil")) {
        val err = assertThrows<CallFinish>("shared dir must reject $forbiddenDir with 403") {
            ProjectDocsService.normalizeDocsDir(forbiddenDir, sharedRoot)
        }
        assertTrue(err.message?.contains("403") == true, "expected 403 for $forbiddenDir")
    }

    for (protectedTarget in listOf(ProjectDocsService.DOCS_KEEP_FILE, ProjectDocsService.AGENT_SHARED_DOCS_KEEP_FILE, ProjectDocsService.AGENT_SHARED_DOCS_ROOT)) {
        assertThrows<CallFinish>("protected docs target must reject mutation: $protectedTarget") {
            ProjectDocsService.ensureMutableDocsTarget(protectedTarget, "删除")
        }
    }

    assertTrue(!SourceStore.isLeanBuildPath("docs/shared/papers/Kuznetsov.pdf"), "docs/shared/ excluded from Lean build paths")

    val tmpRoot = Files.createTempDirectory("vl-unit-ws-template-")
    try {
        val zipBuilder = WorkspaceZipBuilder()
        val missingTplDir = tmpRoot.resolve("tpl-missing").toFile()
        assertTrue(!missingTplDir.exists(), "missingTplDir must not exist initially")
        val zipBytes = zipBuilder.buildZipForCredentials("alice", "11111111-2222-3333-4444-555555555555", "https://example.test", missingTplDir)
        assertTrue(missingTplDir.isDirectory && File(missingTplDir, ".gitignore").isFile && File(missingTplDir, "AGENTS.md").isFile, "populated templateDir")
        assertTrue(File(missingTplDir, "skills/literature-aligned-planning/SKILL.md").isFile && File(missingTplDir, "scripts/voirilean.py").isFile, "populated skill/cli")

        fun readZipEntries(bytes: ByteArray): Map<String, String> {
            val out = linkedMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val ze = zis.nextEntry ?: break
                    out[ze.name] = zis.readAllBytes().toString(StandardCharsets.UTF_8)
                }
            }
            return out
        }

        val entries = readZipEntries(zipBytes)
        assertTrue(entries["skills/literature-aligned-planning/SKILL.md"]?.let { "docs/shared/" in it && "doc-upload" in it } == true, "litSkill check")
        assertTrue(entries["AGENTS.md"]?.let { "docs/shared/" in it && "literature-aligned-planning" in it && "doc-upload" in it && "取得用户明确同意" in it && "create-maintenance-card.example.json" in it && "vl.sh update" in it && "MILESTONE" in it && "genesis-split-milestone.example.json" in it } == true, "AGENTS.md check")
        assertTrue(entries["README.md"]?.contains("vl.sh update") == true, "README.md check")
        assertTrue(entries["templates/create-maintenance-card.example.json"]?.let { "\"kind\": \"MAINTENANCE\"" in it && "取得用户明确同意" in it } == true, "maintTpl check")
        assertTrue(entries["skills/voirilean-workflow/SKILL.md"]?.let { "MAINTENANCE" in it && "取得明确同意" in it && "vl.sh update" in it && "MILESTONE" in it && "语法预检" !in it } == true, "workflowSkill check")
        assertTrue(entries["skills/lean-proof-and-notes/SKILL.md"]?.let { "MAINTENANCE" in it && "取得用户明确同意" in it } == true, "leanSkill check")
        assertTrue(entries["skills/card-splitting-dag/SKILL.md"]?.contains("literature-aligned-planning") == true, "splitSkill check")
        assertTrue(entries["scripts/voirilean.py"]?.let { "doc-write" in it && "doc-upload" in it && "doc-rename" in it && "doc-delete" in it && "MAINTENANCE" in it && "取得用户明确同意" in it && "def cmd_update(" in it && "/work/workspace.zip" in it } == true, "voirilean.py check")
        assertTrue(".voirilean/managed-files.json" !in entries, "workspace ZIP must no longer emit unused .voirilean/managed-files.json")
        assertTrue(entries[".voirilean/credentials.json"]?.let { "\"alice\"" in it && "11111111-2222-3333-4444-555555555555" in it && "\"workspaceVersion\": 1" in it } == true, "credentials.json check")

        val emptyTplDir = tmpRoot.resolve("tpl-empty").toFile().apply { assertTrue(mkdirs(), "create emptyTplDir") }
        val emptyZipBytes = zipBuilder.buildZipForCredentials("alice", "11111111-2222-3333-4444-555555555555", "https://example.test", emptyTplDir)
        assertTrue(File(emptyTplDir, "AGENTS.md").isFile && emptyZipBytes.isNotEmpty(), "empty templateDir populated")

        val agentsPath = missingTplDir.toPath().resolve("AGENTS.md")
        Files.writeString(agentsPath, Files.readString(agentsPath) + "\nCUSTOM_ADMIN_RULE\n", StandardCharsets.UTF_8)
        val customSkillPath = missingTplDir.toPath().resolve("skills/custom-lab/SKILL.md")
        Files.createDirectories(customSkillPath.parent)
        Files.writeString(customSkillPath, "# Custom Lab Skill\n", StandardCharsets.UTF_8)
        val decoyCredsPath = missingTplDir.toPath().resolve(".voirilean/credentials.json")
        Files.createDirectories(decoyCredsPath.parent)
        Files.writeString(decoyCredsPath, """{"username":"decoy-user"}""" + "\n", StandardCharsets.UTF_8)

        val customEntries = readZipEntries(zipBuilder.buildZipForCredentials("bob", "22222222-3333-4444-5555-666666666666", "https://custom.test", missingTplDir, 7))
        assertTrue("CUSTOM_ADMIN_RULE" in Files.readString(agentsPath), "templateDir AGENTS.md preserved")
        assertTrue(customEntries["AGENTS.md"]?.contains("CUSTOM_ADMIN_RULE") == true, "ZIP reflects admin customization")
        assertTrue(customEntries["skills/custom-lab/SKILL.md"] == "# Custom Lab Skill\n", "ZIP includes custom skill")
        val bobCreds = customEntries[".voirilean/credentials.json"]
        assertTrue(bobCreds != null && "\"bob\"" in bobCreds && "22222222-3333-4444-5555-666666666666" in bobCreds && "\"workspaceVersion\": 7" in bobCreds && "decoy-user" !in bobCreds, "credentials overridden")

        val carolCreds = readZipEntries(zipBuilder.buildZipForCredentials("carol", "33333333-4444-5555-6666-777777777777", "https://custom.test", missingTplDir, 0))[".voirilean/credentials.json"]
        assertTrue(carolCreds != null && "\"workspaceVersion\": 0" in carolCreds, "raw workspaceVersion=0 preserved")

        // 3e. Real `bash scripts/vl.sh update` self-update with path-traversal / runtime preservation & 401 guard
        val selfUpdTplDir = tmpRoot.resolve("tpl-self-update").toFile()
        zipBuilder.ensureTemplateDirPopulated(selfUpdTplDir)
        for ((rel, body) in listOf(
            "sessions/leak/draft.lean" to "-- leak\n",
            "downloads/demo/leak.pdf" to "leak",
        )) {
            val p = selfUpdTplDir.toPath().resolve(rel)
            Files.createDirectories(p.parent)
            Files.writeString(p, body, StandardCharsets.UTF_8)
        }

        val expectedUuid = "44444444-5555-6666-7777-888888888888"
        val servedZipRef = AtomicReference<ByteArray>()
        val servedStatusRef = AtomicReference(200)
        val seenUuidRef = AtomicReference<String?>()
        val seenAuthRef = AtomicReference<String?>()

        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            httpServer.createContext("/work/workspace.zip") { exchange ->
                seenUuidRef.set(exchange.requestHeaders.getFirst("X-User-UUID"))
                seenAuthRef.set(exchange.requestHeaders.getFirst("Authorization"))
                val code = servedStatusRef.get()
                if (code != 200 || seenUuidRef.get() != expectedUuid || seenAuthRef.get() != null) {
                    val err = """{"code":401,"subStatus":1002,"message":"X-User-UUID 无效或已禁用","data":null}""".toByteArray(StandardCharsets.UTF_8)
                    exchange.responseHeaders.set("Content-Type", "application/json")
                    exchange.sendResponseHeaders(401, err.size.toLong())
                    exchange.responseBody.write(err)
                    exchange.close()
                    return@createContext
                }
                val payload = servedZipRef.get()
                exchange.responseHeaders.set("Content-Type", "application/zip")
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.write(payload)
                exchange.close()
            }
            httpServer.start()
            val baseUrl = "http://127.0.0.1:${httpServer.address.port}"

            val v1Zip = zipBuilder.buildZipForCredentials("alice", expectedUuid, baseUrl, selfUpdTplDir, 1)
            val wsSelfUpdate = tmpRoot.resolve("ws-self-update")
            ZipInputStream(ByteArrayInputStream(v1Zip)).use { zis ->
                while (true) {
                    val ze = zis.nextEntry ?: break
                    assertTrue(!ze.name.startsWith("sessions/") && !ze.name.startsWith("downloads/"), "must exclude stray runtime path: ${ze.name}")
                    val out = wsSelfUpdate.resolve(ze.name)
                    Files.createDirectories(out.parent)
                    Files.write(out, zis.readAllBytes())
                }
            }
            assertTrue(wsSelfUpdate.resolve("scripts/vl.sh").toFile().setExecutable(true, false), "chmod vl.sh")
            assertTrue(wsSelfUpdate.resolve("scripts/voirilean.py").toFile().setExecutable(true, false), "chmod voirilean.py")

            val localSessionDraft = wsSelfUpdate.resolve("sessions/sess-1/draft.lean").also { Files.createDirectories(it.parent); Files.writeString(it, "theorem local_draft : True := trivial\n") }
            val localDownload = wsSelfUpdate.resolve("downloads/demo/paper.pdf").also { Files.createDirectories(it.parent); Files.writeString(it, "%PDF-1.4-LOCAL-KEEP") }
            val localUntracked = wsSelfUpdate.resolve("local-note.txt").also { Files.writeString(it, "keep-my-untracked-file\n") }

            val v2Agents = selfUpdTplDir.toPath().resolve("AGENTS.md")
            Files.writeString(v2Agents, Files.readString(v2Agents) + "\nV2_UPDATED_MARKER\n")
            val v2NewSkill = selfUpdTplDir.toPath().resolve("skills/v2-new/SKILL.md").also { Files.createDirectories(it.parent); Files.writeString(it, "# New V2 Skill\n") }

            val v2Zip = zipBuilder.buildZipForCredentials("alice", expectedUuid, baseUrl, selfUpdTplDir, 2)
            servedZipRef.set(v2Zip)

            fun runVlUpdate(): Triple<Int, String, String> {
                val pb = ProcessBuilder("bash", "scripts/vl.sh", "update").apply {
                    directory(wsSelfUpdate.toFile())
                    environment()["NO_PROXY"] = "127.0.0.1,localhost"
                    environment()["no_proxy"] = "127.0.0.1,localhost"
                }
                val proc = pb.start()
                val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
                val err = proc.errorStream.readAllBytes().toString(StandardCharsets.UTF_8)
                assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "vl.sh update timed out")
                return Triple(proc.exitValue(), out, err)
            }

            // 1) Upgrade v1 -> v2
            val (rc1, out1, err1) = runVlUpdate()
            assertTrue(rc1 == 0, "vl.sh update v1->v2 must exit 0, rc=$rc1 stdout=$out1 stderr=$err1")
            assertTrue(seenUuidRef.get() == expectedUuid && seenAuthRef.get() == null, "must auth strictly with X-User-UUID")
            val upd1 = dataJson.parseToJsonElement(out1) as kotlinx.serialization.json.JsonObject
            assertTrue(
                upd1["ok"]?.toString() == "true" &&
                    upd1["oldWorkspaceVersion"]?.toString() == "1" &&
                    upd1["newWorkspaceVersion"]?.toString() == "2" &&
                    upd1["changed"]?.toString() == "true" &&
                    "\"skills/v2-new/SKILL.md\"" in (upd1["updatedFiles"]?.toString() ?: ""),
                "update JSON mismatch: $out1",
            )
            assertTrue("V2_UPDATED_MARKER" in Files.readString(wsSelfUpdate.resolve("AGENTS.md")), "AGENTS.md updated")
            assertTrue(Files.isRegularFile(wsSelfUpdate.resolve("skills/v2-new/SKILL.md")), "new v2 skill extracted")
            assertTrue("\"workspaceVersion\": 2" in Files.readString(wsSelfUpdate.resolve(".voirilean/credentials.json")), "credentials v2")
            assertTrue(Files.isExecutable(wsSelfUpdate.resolve("scripts/vl.sh")) && Files.isExecutable(wsSelfUpdate.resolve("scripts/voirilean.py")), "scripts executable")
            assertTrue(
                Files.readString(localSessionDraft) == "theorem local_draft : True := trivial\n" &&
                    Files.readString(localDownload) == "%PDF-1.4-LOCAL-KEEP" &&
                    Files.readString(localUntracked) == "keep-my-untracked-file\n",
                "local runtime state preserved verbatim",
            )

            // 2) Second run idempotency
            val (rc2, out2, err2) = runVlUpdate()
            assertTrue(rc2 == 0, "second vl.sh update must exit 0, stderr=$err2")
            val upd2 = dataJson.parseToJsonElement(out2) as kotlinx.serialization.json.JsonObject
            assertTrue(upd2["changed"]?.toString() == "false" && upd2["updatedFiles"]?.toString() == "[]", "second update must be no-op: $out2")

            // 3) Path traversal / protected path guard in incoming ZIP
            val evilBaos = ByteArrayOutputStream()
            ZipOutputStream(evilBaos).use { zos ->
                zos.putNextEntry(ZipEntry("sessions/sess-1/draft.lean"))
                zos.write("hacked".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            servedZipRef.set(evilBaos.toByteArray())
            val (rcEvil, _, errEvil) = runVlUpdate()
            assertTrue(rcEvil != 0 && "protected path" in errEvil, "ZIP overwriting sessions/ must be rejected: $errEvil")
            assertTrue(Files.readString(localSessionDraft) == "theorem local_draft : True := trivial\n", "local session draft untouched")

            // 4) HTTP 401 failure leaves credentials untouched
            servedStatusRef.set(401)
            val (rc4, _, err4) = runVlUpdate()
            assertTrue(rc4 == 1, "HTTP 401 must exit 1, stderr=$err4")
            assertTrue("\"workspaceVersion\": 2" in Files.readString(wsSelfUpdate.resolve(".voirilean/credentials.json")), "credentials untouched after 401")
        } finally {
            httpServer.stop(0)
        }
    } finally {
        FileUtils.deleteRecursivelySafe(tmpRoot.toFile())
    }
    println("[PASS] Shared docs/shared/ scoping, 403/root guards & literature-aligned-planning workspace bundle")
}

private fun testPanelRedesignDtosAndMonitorRanges() {
    assertTrue(SystemSampler.detectOsPlatform("Linux", "amd64") == "Linux x86_64", "Linux amd64")
    assertTrue(SystemSampler.detectOsPlatform("Linux", "aarch64") == "Linux arm64", "Linux aarch64")
    assertTrue(SystemSampler.detectOsPlatform("Mac OS X", "aarch64") == "macOS arm64", "macOS aarch64")
    assertTrue(SystemSampler.detectOsPlatform("Windows 11", "amd64") == "Windows x86_64", "Windows amd64")

    val telemetry = TelemetryStore()
    val registry = WorkerRegistry()
    val emptyWorkload = MonitorWorkloadBundle(emptyList(), emptyMap(), emptyMap(), 0, 0)
    for ((rangeKey, expectedBucket) in listOf("1h" to 30L, "6h" to 180L, "24h" to 720L, "3d" to 2160L)) {
        val snap = telemetry.buildMonitorSnapshot(rangeKey, registry, emptyWorkload, null)
        assertTrue(snap.bucket == expectedBucket, "MonitorSnapshot bucket mismatch for $rangeKey: ${snap.bucket}")
    }
    val fallbackSnap = telemetry.buildMonitorSnapshot("5h", registry, emptyWorkload, null)
    assertTrue(fallbackSnap.bucket == 30L, "Unknown range '5h' must normalize to '1h' (bucket=30), got: ${fallbackSnap.bucket}")

    val ownerId = UserId(7)
    val ownerRec = UserRecord(
        id = ownerId,
        username = "alice",
        displayName = "Alice",
        email = "alice@example.com",
        passwordHash = "x",
        workUuid = "u-1",
        mcpToken = "m-1",
        permission = Permission.USER,
        disabled = false,
        lastPasswordChange = Instant.fromEpochSeconds(0),
        createdAt = Instant.fromEpochSeconds(0),
    )
    val nodeId = WorkerNodeId("22222222-2222-3333-4444-555555555555")
    val nodeRec = sampleWorkerNode(
        id = nodeId,
        ownerUserId = ownerId,
        nodeName = "gpu-1",
        remoteAddress = "10.0.0.9",
        osPlatform = "Linux x86_64",
        cpuCores = 16,
    )
    val sampleWorkload = MonitorWorkloadBundle(
        nodes = listOf(nodeRec),
        ownerMap = mapOf(ownerId to ownerRec),
        activeByNode = mapOf(
            nodeId.value to listOf(MonitorActiveJob("job-9", "demo", "P01", JobKind.ACCEPTANCE, "compiling")),
        ),
        queuedAcceptanceCount = 1,
        queuedDiagnosticCount = 2,
    )
    val monitorJson = dataJson.encodeToString(telemetry.buildMonitorSnapshot("1h", registry, sampleWorkload, null))
    assertTrue(
        """"osPlatform":"Linux x86_64"""" in monitorJson &&
            """"ownerUsername":"alice"""" in monitorJson &&
            """"ownerDisplayName":"Alice"""" in monitorJson &&
            """"cardCode":"P01"""" in monitorJson &&
            """"label":""" !in monitorJson &&
            "alice@example.com" !in monitorJson &&
            "secret-host" !in monitorJson &&
            "10.0.0.9" !in monitorJson &&
            "recentJobs" !in monitorJson &&
            "unassignedJobs" !in monitorJson &&
            "idleClaims" !in monitorJson &&
            "hostname" !in monitorJson &&
            "lastSeenAt" !in monitorJson,
        "Slimmed MonitorSnapshot JSON mismatch: $monitorJson",
    )

    val progressNode = ProgressNode("P01A", "Child Lemma", CardKind.PROOF, "completed", 10, 2, "P01", true)
    val nodeJson = dataJson.encodeToString(progressNode)
    assertTrue(""""parentCardCode":"P01"""" in nodeJson && """"splitRolledBack":true""" in nodeJson, "ProgressNode serialization")

    val leanMod = LeanModule("Demo.Impl.P01A", "src/Demo/Impl/P01A.lean", listOf("Demo.Specs.Defs"), emptyList(), listOf("P01A"), listOf("notes/P01A.tex"), "abc123", 1, listOf(DeclarationIndexEntry("lemma1", 5)))
    val modJson = dataJson.encodeToString(leanMod)
    assertTrue(""""id":"Demo.Impl.P01A"""" in modJson && """"notePaths":["notes/P01A.tex"]""" in modJson, "LeanModule serialization")

    val opsRow = OpsJobRow(
        "job-1", "demo", "P01A", "Child Lemma", "sess-1",
        JobKind.ACCEPTANCE, "SUCCEEDED", "DONE",
        "alice", "Alice", "worker-1",
        "src/Targets/P01A.lean", 1, 0, null, 12L, false,
        1200L, 450L, 9800L, 620L, 10870L,
        1700000000L, 1700000001L, 1700000012L,
        "编译主库", 10L, 20L, "modules",
    )
    val opsJson = dataJson.encodeToString(opsRow)
    assertTrue(
        """"waitMs":1200""" in opsJson && """"prepareMs":450""" in opsJson && """"buildMs":9800""" in opsJson &&
            """"auditMs":620""" in opsJson && """"durationMs":10870""" in opsJson &&
            """"activeStepLabel":"编译主库"""" in opsJson && """"activeStepProgressCurrent":10""" in opsJson && """"activeStepProgressTotal":20""" in opsJson,
        "OpsJobRow serialization",
    )

    // PanelJobDetailResponse embeds job: OpsJobRow without projectSlug or projectTitle
    val jobDetail = PanelJobDetailResponse(
        job = opsRow.copy(autoDomino = true),
        targetPaths = listOf("src/Targets/P01A.lean"),
        attempts = emptyList(),
    )
    val jobDetailJson = dataJson.encodeToString(jobDetail)
    assertTrue(""""job":{""" in jobDetailJson && """"autoDomino":true""" in jobDetailJson && "projectSlug" !in jobDetailJson && "projectTitle" !in jobDetailJson, "PanelJobDetailResponse serialization: $jobDetailJson")

    // SlowJobEntry includes sessionId
    val slowEntry = SlowJobEntry(id = "job-1", projectId = "demo", cardCode = "P01A", sessionId = "sess-1", state = "passed", finishedAt = 1700000012L)
    assertTrue(""""sessionId":"sess-1"""" in dataJson.encodeToString(slowEntry), "SlowJobEntry must serialize sessionId")

    // AuthUser includes optional activeSessionsCount & workerNodesCount (UserProfile merged)
    val authUser = AuthUser(
        id = UserId(1), username = "alice", displayName = "Alice", email = "alice@test",
        permission = Permission.USER, canCreateProject = false, workUuid = "uuid-1",
        activeSessionsCount = 2, workerNodesCount = 1,
    )
    val authJson = dataJson.encodeToString(authUser)
    assertTrue(""""activeSessionsCount":2""" in authJson && """"workerNodesCount":1""" in authJson, "AuthUser profile counts serialization")

    // ReadFileResponse includes optional projectId & default owned=false (encoded by HTTP contentNegotiationJson)
    val docRead = ReadFileResponse(projectId = ProjectId("demo"), path = "OVERVIEW.md", content = "hi", startLine = 1, endLine = 1, totalLines = 1, truncated = false, size = 2L, sha256 = "0".repeat(64))
    val docReadJson = contentNegotiationJson.encodeToString(docRead)
    assertTrue(""""projectId":"demo"""" in docReadJson && """"owned":false""" in docReadJson, "ReadFileResponse serialization: $docReadJson")

    val claimRow = ActiveClaimRow("sess-1", "demo", "P01A", "Child Lemma", "active", 1, "alice", "Alice", 1700000123L, "run-1", "glm-5.4")
    val claimJson = dataJson.encodeToString(claimRow)
    assertTrue(""""createdAt":1700000123""" in claimJson && """"ownerUserId":1""" in claimJson && """"agentRunId":"run-1"""" in claimJson && """"agentModel":"glm-5.4"""" in claimJson, "ActiveClaimRow serialization: $claimJson")

    val readyRow = ReadyCardRow("demo", "P02", "Next Lemma", CardKind.PROOF, "src/Targets/P02.lean", listOf("src/Demo/Impl/P02.lean"), 1, 1700000456L)
    val opsSnap = OperationsSnapshot(
        1700000500L,
        8,
        2,
        emptyList(),
        emptyList(),
        listOf(claimRow),
        listOf(readyRow),
        finishedJobsCount = 120L,
        recentSessionOutcomes = mapOf("sess-9" to "completed"),
        recentJobOutcomes = mapOf("job-9" to "passed", "job-8" to "failed"),
    )
    val opsSnapJson = dataJson.encodeToString(opsSnap)
    assertTrue(
        """"activeJobs":[]""" in opsSnapJson &&
            """"finishedJobsCount":120""" in opsSnapJson &&
            """"readyCards":[""" in opsSnapJson &&
            """"recentSessionOutcomes":{"sess-9":"completed"}""" in opsSnapJson &&
            """"recentJobOutcomes":{"job-9":"passed","job-8":"failed"}""" in opsSnapJson &&
            "recentJobs" !in opsSnapJson &&
            "formalRecent" !in opsSnapJson &&
            "ordinaryRecent" !in opsSnapJson,
        "OperationsSnapshot serialization: $opsSnapJson",
    )

    val runsPage = AgentRunsPageResponse(Slice(42L, 0L, emptyList()), activeCount = 2, totalCount = 42)
    val runsPageJson = dataJson.encodeToString(runsPage)
    assertTrue(""""activeCount":2""" in runsPageJson && """"totalCount":42""" in runsPageJson && """"totalSize":42""" in runsPageJson, "AgentRunsPageResponse serialization")
    assertTrue(likePattern("   ") == null, "blank search produces null LIKE pattern")
    assertTrue(likePattern("  Foo%Bar_Baz\\Qux ") == """%foo\%bar\_baz\\qux%""", "likePattern trims, lowercases, and escapes SQL wildcards")

    val cardItem = ProjectCardItem("P01A", "Child Lemma", CardKind.PROOF, "ready", listOf("P01"), listOf("src/Demo/Impl/P01A.lean"), "src/Targets/P01A.lean", 1700000456L)
    val cardItemJson = dataJson.encodeToString(cardItem)
    assertTrue(""""updatedAt":1700000456""" in cardItemJson && "description" !in cardItemJson, "ProjectCardItem serialization")

    val cardSession = PanelCardSessionItem(
        "sess-1", "COMPLETED", "alice", "Alice", null,
        2, "ACCEPTANCE", "SUCCEEDED",
        "2026-12-18T10:00:00Z", "2026-12-18T10:15:00Z", 900000L,
        feedbackId = "fb-1", feedbackKind = "INVALID_STATEMENT", feedbackReason = "INVALID_STATEMENT",
    )
    val cardSessJson = dataJson.encodeToString(cardSession)
    assertTrue(""""endedAt":"2026-12-18T10:15:00Z"""" in cardSessJson && """"durationMs":900000""" in cardSessJson && """"feedbackId":"fb-1"""" in cardSessJson && """"feedbackKind":"INVALID_STATEMENT"""" in cardSessJson, "PanelCardSessionItem serialization")

    val sessDetail = PanelSessionDetailResponse(
        "sess-1", "demo", "P01A", "Child Lemma", CardKind.PROOF, "COMPLETED",
        "alice", "Alice", null,
        "2026-12-18T10:00:00Z", "2026-12-18T10:15:00Z", 900000L,
        listOf(opsRow),
    )
    val sessDetailJson = dataJson.encodeToString(sessDetail)
    assertTrue(""""jobs":[""" in sessDetailJson && """"auditMs":620""" in sessDetailJson && """"durationMs":10870""" in sessDetailJson, "PanelSessionDetailResponse serialization")

    // 3. JobLogStore incremental offset streaming to EOF
    val logRoot = Files.createTempDirectory("vl-unit-joblog-stream")
    try {
        val logStore = JobLogStore(logRoot.toFile())
        val fullLog = "line1: prepare\nline2: build mathlib cache hit\nline3: axiom audit OK — 完成！\n"
        Files.writeString(logRoot.resolve("job-stream-1.log"), fullLog, StandardCharsets.UTF_8)
        val nowInst = Clock.System.now()
        val summary = JobSummary(
            id = JobId("job-stream-1"), projectId = ProjectId("demo"), sessionId = null, cardId = null, userId = null,
            kind = JobKind.REBUILD, state = JobState.PASSED,
            workerNodeId = WorkerNodeId("worker-1"), targetPaths = emptyList(),
            publishedRevisionSeq = 1L, autoDomino = false,
            attempt = 1, exitCode = 0, failureReason = null,
            durationMs = 2800L, prepareMs = 300L, buildMs = 2100L, auditMs = 400L,
            createdAt = nowInst, startedAt = nowInst, finishedAt = nowInst,
        )
        val reassembled = StringBuilder()
        var offset = 0L
        var chunks = 0
        var lastSlice: JobLogSlice? = null
        while (chunks < 20) {
            val slice = logStore.readLogSlice(summary, offset, 24)
            lastSlice = slice
            reassembled.append(slice.content)
            offset = slice.nextOffset
            chunks++
            if (slice.eof) break
        }
        assertTrue(reassembled.toString() == fullLog, "JobLogStore streaming mismatch: $reassembled")
        assertTrue(chunks >= 3 && lastSlice != null, "expected multiple chunks, got $chunks")
        assertTrue(!lastSlice!!.expired && """"eof":true""" in dataJson.encodeToString(lastSlice), "JobLogSlice eof:true & expired:false")
        Files.delete(logRoot.resolve("job-stream-1.log"))
        val expiredSlice = logStore.readLogSlice(summary, 0L, 1024)
        assertTrue(expiredSlice.expired && expiredSlice.eof && expiredSlice.content.isEmpty(), "deleted terminal log must report expired=true: $expiredSlice")
    } finally {
        FileUtils.deleteRecursivelySafe(logRoot.toFile())
    }
    println("[PASS] Panel redesign DTOs, monitor range normalization (1h|6h|24h|3d) & incremental job log streaming")
}

private fun testProjectDisplayOrdering() {
    val unsorted = listOf(
        sampleProject("aaa-archived-oldest", ProjectStatus.ARCHIVED, createdAt = Instant.parse("2025-01-01T00:00:00Z")),
        sampleProject("bbb-completed-later", ProjectStatus.COMPLETED, createdAt = Instant.parse("2026-03-01T00:00:00Z")),
        sampleProject("ccc-active-later", ProjectStatus.ACTIVE, createdAt = Instant.parse("2026-05-01T00:00:00Z")),
        sampleProject("zzz-active-earlier", ProjectStatus.ACTIVE, createdAt = Instant.parse("2026-02-01T00:00:00Z")),
        sampleProject("mmm-completed-earlier", ProjectStatus.COMPLETED, createdAt = Instant.parse("2026-01-15T00:00:00Z")),
        sampleProject("bbb-active-tie", ProjectStatus.ACTIVE, createdAt = Instant.parse("2026-02-01T00:00:00Z")),
        sampleProject("zzz-archived-later", ProjectStatus.ARCHIVED, createdAt = Instant.parse("2026-06-01T00:00:00Z")),
    )
    val actual = unsorted.sortedWith(Projects.DISPLAY_COMPARATOR).map { it.id.value }
    val expected = listOf(
        "bbb-active-tie",
        "zzz-active-earlier",
        "ccc-active-later",
        "mmm-completed-earlier",
        "bbb-completed-later",
        "aaa-archived-oldest",
        "zzz-archived-later",
    )
    assertTrue(actual == expected, "Project display ordering mismatch: expected=$expected actual=$actual")
    println("[PASS] Project display ordering (ACTIVE -> COMPLETED -> ARCHIVED, createdAt ASC, id tie-break)")
}

private fun testInterProjectDependenciesUnitChecks() {
    assertTrue(LeanImportsGenerator.defaultModuleRootFromSlug("dep-a") == "DepA", "defaultModuleRootFromSlug(dep-a)")
    assertTrue(LeanImportsGenerator.defaultModuleRootFromSlug("huang_sensitivity") == "HuangSensitivity", "defaultModuleRootFromSlug(huang_sensitivity)")
    assertTrue(LeanImportsGenerator.defaultModuleRootFromSlug("main") == "MainProj", "reserved slug 'main' must auto-suffix")
    assertTrue(LeanImportsGenerator.validateModuleRoot("MyProj_2") == null, "valid moduleRoot must pass")
    for (bad in listOf("Specs", "Impl", "Targets", "Main", "Mathlib", "Lean", "lowerCase", "A", "Bad-Dash")) {
        assertTrue(LeanImportsGenerator.validateModuleRoot(bad) != null, "validateModuleRoot must reject: $bad")
    }

    val ok2Lib = LeanImportsGenerator.defaultLakefileToml(ProjectId("dep-b"), "DepB")
    assertTrue("""name = "DepB"""" in ok2Lib && """name = "Targets"""" in ok2Lib, "default 2-lib lakefile must include DepB and Targets")

    val batDep = ExternalLakeDependency("batteries", "https://github.com/leanprover-community/batteries.git", "v4.16.0")
    val mathDep16 = ExternalLakeDependency("mathlib", "https://github.com/leanprover-community/mathlib4.git", "v4.16.0")
    val mathDep17 = ExternalLakeDependency("mathlib", "https://github.com/leanprover-community/mathlib4.git", "v4.17.0")
    val lfPure = LeanImportsGenerator.defaultLakefileToml(ProjectId("up-pure"), "UpPure")
    val lfBat = LeanImportsGenerator.defaultLakefileToml(ProjectId("up-bat"), "UpBat", externalDeps = listOf(batDep))
    val lfMath16 = LeanImportsGenerator.defaultLakefileToml(ProjectId("dn-m16"), "DnM16", externalDeps = listOf(mathDep16))
    val lfBatMath16 = LeanImportsGenerator.defaultLakefileToml(ProjectId("dn-bm16"), "DnBM16", externalDeps = listOf(batDep, mathDep16))
    val lfMath17 = LeanImportsGenerator.defaultLakefileToml(ProjectId("dn-m17"), "DnM17", externalDeps = listOf(mathDep17))
    assertTrue(LakefileToml.extractExternalDependencies(lfBatMath16) == listOf(batDep, mathDep16), "extractExternalDependencies round-trip")
    assertTrue(LakefileToml.isExternalEnvSuperset(lfPure, lfMath16), "pure upstream -> mathlib downstream must be compatible")
    assertTrue(LakefileToml.isExternalEnvSuperset(lfBat, lfBatMath16), "batteries upstream -> batteries+mathlib downstream must be compatible")
    assertTrue(!LakefileToml.isExternalEnvSuperset(lfMath16, lfPure), "mathlib upstream -> pure downstream must fail")
    assertTrue(!LakefileToml.isExternalEnvSuperset(lfMath16, lfMath17), "mathlib v4.16 -> v4.17 version conflict must fail")

    val depASpec = InternalDepSpec(ProjectId("dep-a"), "dep_a", "DepA")
    val synced = LeanImportsGenerator.syncInternalRequires(ok2Lib, listOf(depASpec))
    assertTrue(LeanImportsGenerator.INTERNAL_DEPS_START_MARKER in synced && ".voirilean-deps/dep-a" in synced, "syncInternalRequires")
    val stripped = LeanImportsGenerator.stripInternalRequires(synced)
    assertTrue(".voirilean-deps/dep-a" !in stripped && LeanImportsGenerator.INTERNAL_DEPS_START_MARKER !in stripped, "stripInternalRequires")
    val exportedUpstream = LeanImportsGenerator.buildExportedUpstreamLakefileToml(synced, "DepB", listOf(depASpec))
    assertTrue("""name = "DepB"""" in exportedUpstream && """name = "Targets"""" !in exportedUpstream && ".voirilean-deps/dep-a" in exportedUpstream, "buildExportedUpstreamLakefileToml: $exportedUpstream")

    val manifestPlain = """{"version":"1.1.0","packagesDir":".lake/packages","packages":[],"lakeDir":".lake"}"""
    val manifestWithInternalPath = """{"version":"1.1.0","packagesDir":".lake/packages","packages":[{"type":"path","name":"dep_a","dir":".voirilean-deps/dep-a"}],"lakeDir":".lake"}"""
    val envBase = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", ok2Lib, manifestPlain)
    val envWithInternal = SourceStore.computeRuntimeEnvHash("leanprover/lean4:v4.16.0", synced, manifestWithInternalPath)
    assertTrue(envBase == envWithInternal, "Internal .voirilean-deps must NOT alter runtimeEnvHash")

    val revImpl = SourceChecks.scanTexts(mapOf("src/Demo/Impl/Bad.lean" to "import Targets.C01\ntheorem x : True := sorry\n"), listOf("sorry"), setOf("src/Demo/Impl/Bad.lean"))
    assertTrue(!revImpl.passed && revImpl.violations.any { it.token == "import Targets" }, "Impl importing Targets rejected even when exempt")
    val revSpec = SourceChecks.scanTexts(mapOf("src/Demo/Specs/Bad.lean" to "import Targets\ndef y : Nat := 0\n"), listOf("sorry"), setOf("src/Demo/Specs/Bad.lean"))
    assertTrue(!revSpec.passed && revSpec.violations.any { it.token == "import Targets" }, "Specs importing Targets rejected even when exempt")
    val revCommentOk = SourceChecks.scanTexts(mapOf("src/Demo/Impl/Ok.lean" to "-- import Targets.C01\ndef s := \"import Targets.C02\"\nimport Demo.Specs.Basic\n"), listOf("sorry"))
    assertTrue(revCommentOk.passed, "Comments/strings mentioning import Targets must not false-positive")

    val depHits = SourceChecks.findImportsOfModuleRoot(
        mapOf(
            "src/DepB/Impl/Use.lean" to "import DepA.Impl.Base\n-- import DepA.Commented\ndef x := 1\n",
            "src/DepB/Specs/S.lean" to "import DepA\n",
            "src/DepB/Impl/Clean.lean" to "import DepAB.Other\ndef s := \"import DepA\"\n",
        ),
        "DepA",
    )
    assertTrue(depHits.size == 2, "findImportsOfModuleRoot must find exact 2 real imports: $depHits")

    val sampleManifest = mapOf(
        "lean-toolchain" to FileEntry("1".repeat(64), 20L),
        "lakefile.toml" to FileEntry("2".repeat(64), 100L),
        "lake-manifest.json" to FileEntry("3".repeat(64), 50L),
    )
    val pKey0 = BuildArtifactLayout.portableCompatibilityKey(sampleManifest, "env1", "")
    val pKey1 = BuildArtifactLayout.portableCompatibilityKey(sampleManifest, "env1", "fp-rev-1")
    val pKey2 = BuildArtifactLayout.portableCompatibilityKey(sampleManifest, "env1", "fp-rev-2")
    assertTrue(pKey0 != pKey1 && pKey1 != pKey2, "portableCompatibilityKey must vary with depsFingerprint")

    val tmpDeps = Files.createTempDirectory("vl-unit-dep-artifacts")
    try {
        val seedCache = BuildSeedCache(tmpDeps.resolve("seed-cache").toFile())
        val sKey0 = seedCache.compatibilityKey(sampleManifest, "env1", "")
        val sKey1 = seedCache.compatibilityKey(sampleManifest, "env1", "fp-rev-1")
        val sKey2 = seedCache.compatibilityKey(sampleManifest, "env1", "fp-rev-2")
        assertTrue(sKey0 != sKey1 && sKey1 != sKey2, "BuildSeedCache.compatibilityKey must vary with depsFingerprint")

        val store = BuildArtifactStore(tmpDeps.resolve("art-store").toFile())
        val bModOlean = "depa-mod-olean".toByteArray(StandardCharsets.UTF_8)
        val bModTrace = "depa-mod-trace".toByteArray(StandardCharsets.UTF_8)
        val bTgtOlean = "depa-tgt-olean".toByteArray(StandardCharsets.UTF_8)
        val bTgtTrace = "depa-tgt-trace".toByteArray(StandardCharsets.UTF_8)
        val sModO = FileUtils.sha256Hex(bModOlean)
        val sModT = FileUtils.sha256Hex(bModTrace)
        val sTgtO = FileUtils.sha256Hex(bTgtOlean)
        val sTgtT = FileUtils.sha256Hex(bTgtTrace)
        val srcModSha = "a".repeat(64)
        val srcTgtSha = "b".repeat(64)
        val depAManifest = mapOf(
            "lean-toolchain" to FileEntry("1".repeat(64), 20L),
            "lakefile.toml" to FileEntry("2".repeat(64), 100L),
            "src/DepA/Impl/Base.lean" to FileEntry(srcModSha, 50L),
            "src/Targets/C01.lean" to FileEntry(srcTgtSha, 40L),
        )
        val activeCompat = BuildArtifactLayout.portableCompatibilityKey(depAManifest, "env1", "")
        val modRefs = listOf(ArtifactFileRef("lib/DepA/Impl/Base.olean", sModO, bModOlean.size.toLong()), ArtifactFileRef("lib/DepA/Impl/Base.trace", sModT, bModTrace.size.toLong()))
        val tgtRefs = listOf(ArtifactFileRef("lib/Targets/C01.olean", sTgtO, bTgtOlean.size.toLong()), ArtifactFileRef("lib/Targets/C01.trace", sTgtT, bTgtTrace.size.toLong()))
        val modBundle = ModuleArtifactBundle("src/DepA/Impl/Base.lean", srcModSha, BuildArtifactLayout.computeBundleHash(srcModSha, modRefs), modRefs)
        val tgtBundle = ModuleArtifactBundle("src/Targets/C01.lean", srcTgtSha, BuildArtifactLayout.computeBundleHash(srcTgtSha, tgtRefs), tgtRefs)
        val depAId = ProjectId("dep-a")
        store.putVerifiedBlobs(listOf(sModO to bModOlean, sModT to bModTrace, sTgtO to bTgtOlean, sTgtT to bTgtTrace), 1024L * 1024)
        store.stageJobArtifacts(
            "job-pin-1", 1, depAId, depAManifest, activeCompat,
            VerifiedArtifactStageRequest(1, activeCompat, mapOf("src/DepA/Impl/Base.lean" to modBundle, "src/Targets/C01.lean" to tgtBundle)),
            1024L * 1024,
        )
        assertTrue(store.promoteStagedArtifacts(JobId("job-pin-1"), 1, 2L), "promote dep-a@#2 must succeed")

        val exportedCompat = "e".repeat(64)
        assertTrue(store.pinRevisionArtifactsIfMatching(depAId, 2L, exportedCompat, setOf("src/DepA/Impl/Base.lean")), "pinRevisionArtifactsIfMatching must succeed")

        val reloaded = BuildArtifactStore(tmpDeps.resolve("art-store").toFile())
        reloaded.gcUnreferencedAndEnforceCap(1L, 0L, setOf(depAId to 2L))
        assertTrue(reloaded.getActiveManifest(depAId, 1024L * 1024) == null, "active index evicted when cap=1")
        assertTrue(reloaded.hasBlob(sModO) && reloaded.hasBlob(sModT), "protected pinned exported blobs survive GC")
        assertTrue(!reloaded.hasBlob(sTgtO), "Targets blobs stripped from pinned manifest reclaimed")
        reloaded.gcUnreferencedAndEnforceCap(1024L * 1024, 0L, emptySet())
        assertTrue(!reloaded.hasBlob(sModO), "unprotected pinned blobs reclaimed by GC")
    } finally {
        FileUtils.deleteRecursivelySafe(tmpDeps.toFile())
    }
    println("[PASS] Inter-project dependencies unit checks (moduleRoot, 2-lib lakefile, internal requires, reverse-import ban, depsFingerprint, pinned artifact GC)")
}

private fun testProjectRebuildJobKindAndPayload() {
    val rb = JobKind.REBUILD
    assertTrue(rb.isRebuild() && !rb.isFormalAcceptance() && rb.canPublishArtifacts() && rb.requiresTrustedWorker(), "REBUILD flags")
    assertTrue(
        rb.defaultPriority() == 100 &&
            JobKind.ACCEPTANCE.defaultPriority() == 100 &&
            JobKind.SPLIT_TYPECHECK.defaultPriority() == 100 &&
            JobKind.REFUTATION_CHECK.defaultPriority() == 100 &&
            rb.defaultPriority() > JobKind.CHECK.defaultPriority(),
        "Formal/locked jobs must share FIFO priority 100 above diagnostic jobs",
    )
    assertTrue(JobKind.ACCEPTANCE.canPublishArtifacts() && !JobKind.CHECK.canPublishArtifacts(), "canPublishArtifacts flags")
    assertTrue(PendingRebuildPayload(true).clean, "PendingRebuildPayload(true).clean")
    println("[PASS] Project REBUILD JobKind priority, trust, artifact-publish flags & payload")
}

private fun testJobAttemptProgressTracker() {
    // 0. Default step templates
    val rebuildDefaults = JobAttemptProgressTracker.defaultStepsForKind(JobKind.REBUILD, 1000L)
    assertTrue(rebuildDefaults.size == 7 && rebuildDefaults.first().key == "queue" && rebuildDefaults.last().key == "publish_cache", "REBUILD 7 steps")
    val leanDefaults = JobAttemptProgressTracker.defaultStepsForKind(JobKind.LEAN, 1000L)
    assertTrue(leanDefaults.size == 5 && leanDefaults[4].key == "build_lean", "LEAN 5 steps")
    val splitDefaults = JobAttemptProgressTracker.defaultStepsForKind(JobKind.SPLIT_TYPECHECK, 1000L)
    assertTrue(splitDefaults.size == 5 && splitDefaults[4].key == "build_lib", "SPLIT_TYPECHECK 5 steps")

    // 1. wsJson round-trip of WorkerJobProgress with structured stepUpdates
    val sampleFrame: WorkerFrame = WorkerFrame.WorkerJobProgress(
        jobId = "job-ws-rt",
        phase = JobPhase.FULL_BUILD,
        logChunk = "✔ [1/2] Built Demo.Main\n",
        stepUpdates = listOf(
            JobStepUpdate(
                key = "build_lib",
                status = "running",
                detail = "lake build 主库",
                progressCurrent = 1L,
                progressTotal = 2L,
                progressUnit = "modules",
                durationMs = 1234L,
                isLakeBuild = true,
            )
        ),
    )
    val encoded = wsJson.encodeToString(WorkerFrame.serializer(), sampleFrame)
    val decoded = wsJson.decodeFromString(WorkerFrame.serializer(), encoded)
    assertTrue(decoded == sampleFrame, "wsJson round-trip mismatch for WorkerJobProgress with stepUpdates: $decoded")

    // 2. Full structured stepUpdates + chunked Lake build stdout flow + in-memory phase tracking
    val tracker = JobAttemptProgressTracker()
    assertTrue(tracker.resolvePhase("job-prog-1", JobState.QUEUED) == JobPhase.QUEUED, "QUEUED resolves to JobPhase.QUEUED")
    assertTrue(tracker.resolvePhase("job-prog-1", JobState.PASSED) == JobPhase.FINISHED, "Terminal resolves to JobPhase.FINISHED")
    tracker.onAttemptRunning("job-prog-1", JobKind.REBUILD, 1, 1000L, 1002L)
    assertTrue(tracker.resolvePhase("job-prog-1", JobState.RUNNING) == JobPhase.SYNCING, "Running defaults to JobPhase.SYNCING")
    tracker.onProgress(
        jobId = "job-prog-1",
        kind = JobKind.REBUILD,
        attempt = 1,
        phase = JobPhase.FULL_BUILD,
    )
    assertTrue(tracker.resolvePhase("job-prog-1", JobState.RUNNING) == JobPhase.FULL_BUILD, "In-memory phase tracks WorkerJobProgress updates")
    tracker.onProgress(
        jobId = "job-prog-1",
        kind = JobKind.REBUILD,
        attempt = 1,
        stepUpdates = listOf(
            JobStepUpdate("sync_source", "running", "拉取缺失源码 Blob", 0L, 500L, "blobs"),
            JobStepUpdate("sync_source", "running", "拉取缺失源码 Blob", 120L, 500L, "blobs"),
        ),
        nowSec = 1005L,
    )
    val syncBrief = tracker.getActiveStepBrief("job-prog-1")
    assertTrue(syncBrief != null && syncBrief.label == "同步源码" && syncBrief.progressCurrent == 120L && syncBrief.progressTotal == 500L, "ActiveStepBrief sync 120/500")

    tracker.onProgress(
        jobId = "job-prog-1",
        kind = JobKind.REBUILD,
        attempt = 1,
        logChunk = "✔ [6075/7426] Built SelbergSieve.Impl.",
        stepUpdates = listOf(
            JobStepUpdate("source_check", "running", "词法与安全白名单检查"),
            JobStepUpdate("sync_cache", "running", "本地种子命中 (pool=verified, matched=1400/1401 modules)", 1400L, 1401L, "modules"),
            JobStepUpdate("sync_cache", "running", "拉取中央缓存第 2/4 批 · 12.5 MiB", 150L, 300L, "blobs"),
            JobStepUpdate("sync_cache", "passed", "已从中枢回放 10 个模块"),
            JobStepUpdate("build_lib", "running", "lake build 主库与目标契约", isLakeBuild = true),
        ),
        nowSec = 1015L,
    )
    tracker.onProgress(
        jobId = "job-prog-1",
        kind = JobKind.REBUILD,
        attempt = 1,
        logChunk = "GreenTao.Main\nBuild completed successfully.\n",
        nowSec = 1020L,
    )
    val midSteps = tracker.onProgress(
        jobId = "job-prog-1",
        kind = JobKind.REBUILD,
        attempt = 1,
        stepUpdates = listOf(
            JobStepUpdate("build_lib", "passed", durationMs = 4321L, isLakeBuild = true),
            JobStepUpdate("axiom_audit", "running", "运行 VoirileanAxiomAudit.lean"),
            JobStepUpdate("axiom_audit", "passed", "通过 · 13348 条声明", durationMs = 1500L),
            JobStepUpdate("publish_cache", "running", "191.7 MiB raw · 复用中枢 2835 个 Blob · 共 25 批", 0L, 2800L, "blobs"),
            JobStepUpdate("publish_cache", "running", "第 12/25 批 · 92.4/191.7 MiB raw", 1340L, 2800L, "blobs"),
        ),
        nowSec = 1040L,
    )
    val byKey = midSteps.associateBy { it.key }
    assertTrue(byKey.getValue("sync_source").status == "passed" && byKey.getValue("source_check").status == "passed" && byKey.getValue("sync_cache").status == "passed", "early steps passed")
    assertTrue(byKey.getValue("build_lib").let { it.status == "passed" && it.progressCurrent == 1L && it.progressTotal == 1L && it.durationMs == 4321L && it.detail?.contains("已跳过 6,074 个缓存") == true }, "build_lib frozen 1/1 with exact ms")
    assertTrue("build_targets" !in byKey, "REBUILD merges build_lib and Targets into single step")
    assertTrue(byKey.getValue("axiom_audit").let { it.status == "passed" && it.detail?.contains("13348") == true && it.durationMs == 1500L }, "axiom_audit 13348")
    assertTrue(byKey.getValue("publish_cache").let { it.status == "running" && it.progressCurrent == 1340L && it.progressTotal == 2800L }, "publish_cache 1340/2800")

    // 2a. Clean rebuild skipped guard on sync_cache & default sync_source cache hit detail
    tracker.onAttemptRunning("job-prog-clean", JobKind.REBUILD, 1, 1500L, 1501L)
    val cleanSteps = tracker.onProgress(
        jobId = "job-prog-clean",
        kind = JobKind.REBUILD,
        attempt = 1,
        stepUpdates = listOf(
            JobStepUpdate("sync_cache", "skipped", "强制全量重编，跳过缓存", durationMs = 0L),
            JobStepUpdate("sync_cache", "running", "未命中本地种子"),
        ),
        nowSec = 1505L,
    )
    assertTrue(cleanSteps.first { it.key == "sync_source" }.let { it.status == "passed" && it.detail == "已命中本地源码缓存" }, "sync_source auto-passed with cache hit detail")
    assertTrue(cleanSteps.first { it.key == "sync_cache" }.let { it.status == "skipped" && it.durationMs == 0L }, "clean rebuild sync_cache must remain skipped")

    // 2b. Incremental build with Replayed/Fetched/Building interleaving & partial-cache tail
    tracker.onAttemptRunning("job-prog-inc", JobKind.ACCEPTANCE, 1, 2000L, 2001L)
    val incTargets0 = tracker.onProgress(
        jobId = "job-prog-inc",
        kind = JobKind.ACCEPTANCE,
        attempt = 1,
        logChunk = "⚠ [8500/8687] Replayed Targets.P01\n✔ [8600/8687] Fetched Mathlib.Foo\n",
        stepUpdates = listOf(JobStepUpdate("build_lib", "running", "lake build 主库与目标契约", isLakeBuild = true)),
        nowSec = 2005L,
    ).first { it.key == "build_lib" }
    assertTrue(incTargets0.status == "running" && incTargets0.progressCurrent == null && incTargets0.progressTotal == null, "indeterminate before first Built")

    val incTargets1 = tracker.onProgress("job-prog-inc", JobKind.ACCEPTANCE, 1, "✔ [8683/8687] Built Targets.P51\n", nowSec = 2008L).first { it.key == "build_lib" }
    assertTrue(incTargets1.progressCurrent == 1L && incTargets1.progressTotal == 5L && incTargets1.progressUnit == "modules" && incTargets1.detail?.contains("已跳过 8,682 个缓存") == true, "1/5 modules")

    val incTargetsReplay = tracker.onProgress("job-prog-inc", JobKind.ACCEPTANCE, 1, "⚠ [8684/8687] Replayed Targets.P52\n", nowSec = 2009L).first { it.key == "build_lib" }
    assertTrue(incTargetsReplay.progressCurrent == 1L && incTargetsReplay.progressTotal == 5L, "Replayed keeps 1/5")

    val incTargets2 = tracker.onProgress("job-prog-inc", JobKind.ACCEPTANCE, 1, "✔ [8685/8687] Built Targets.P53\n✖ [8686/8687] Building Targets.P54\n", nowSec = 2012L).first { it.key == "build_lib" }
    assertTrue(incTargets2.progressCurrent == 2L && incTargets2.progressTotal == 4L && incTargets2.detail?.contains("已跳过 8,683 个缓存") == true, "2/4 modules")

    val incTargetsDone = tracker.onProgress("job-prog-inc", JobKind.ACCEPTANCE, 1, "Build completed successfully.\n", nowSec = 2015L).first { it.key == "build_lib" }
    assertTrue(incTargetsDone.status == "passed" && incTargetsDone.progressCurrent == 2L && incTargetsDone.progressTotal == 2L, "partial-cache tail freezes at 2/2")

    // 2c. 100% cache hit
    tracker.onAttemptRunning("job-prog-cached", JobKind.CHECK, 1, 3000L, 3001L)
    tracker.onProgress(
        jobId = "job-prog-cached",
        kind = JobKind.CHECK,
        attempt = 1,
        logChunk = "⚠ [8685/8687] Replayed Targets.C01\nBuild completed successfully.\n",
        stepUpdates = listOf(JobStepUpdate("build_lib", "running", "lake build 主库与目标契约", isLakeBuild = true)),
        nowSec = 3005L,
    )
    val allCachedSteps = tracker.onProgress(
        jobId = "job-prog-cached",
        kind = JobKind.CHECK,
        attempt = 1,
        stepUpdates = listOf(JobStepUpdate("build_lib", "passed", durationMs = 200L, isLakeBuild = true)),
        nowSec = 3011L,
    )
    val stCached = allCachedSteps.first { it.key == "build_lib" }
    assertTrue(stCached.status == "passed" && stCached.progressCurrent == null && stCached.progressTotal == null && stCached.progressUnit == null && stCached.detail == "全部命中缓存（无需重新编译）", "100% cached build_lib: $stCached")

    // 2d. phase2_targets dynamic insertion before publish_cache with Lake progress & dynamic axiom_audit on SPLIT_TYPECHECK
    tracker.onAttemptRunning("job-prog-p2", JobKind.ACCEPTANCE, 1, 4000L, 4001L)
    tracker.onProgress(
        jobId = "job-prog-p2",
        kind = JobKind.ACCEPTANCE,
        attempt = 1,
        logChunk = "Build completed successfully.\n",
        stepUpdates = listOf(JobStepUpdate("build_lib", "running", "lake build 主库与目标契约", isLakeBuild = true)),
        nowSec = 4005L,
    )
    val p2Mid = tracker.onProgress(
        jobId = "job-prog-p2",
        kind = JobKind.ACCEPTANCE,
        attempt = 1,
        logChunk = "✔ [7427/7428] Built Targets.P02\n",
        stepUpdates = listOf(
            JobStepUpdate("build_lib", "passed", durationMs = 500L, isLakeBuild = true),
            JobStepUpdate("axiom_audit", "passed", "通过 · 100 条声明", durationMs = 300L),
            JobStepUpdate("phase2_targets", "running", "lake build 主库与目标契约", isLakeBuild = true),
        ),
        nowSec = 4020L,
    )
    val p2Idx = p2Mid.indexOfFirst { it.key == "phase2_targets" }
    val pubIdx = p2Mid.indexOfFirst { it.key == "publish_cache" }
    assertTrue(p2Idx in 0 until pubIdx, "phase2_targets must be inserted before publish_cache")
    val p2Step = p2Mid[p2Idx]
    assertTrue(p2Step.status == "running" && p2Step.progressCurrent == 1L && p2Step.progressTotal == 2L && p2Step.progressUnit == "modules", "phase2_targets Lake progress 1/2: $p2Step")
    assertTrue(p2Mid.first { it.key == "build_lib" }.status == "passed", "build_lib stays passed")
    val p2Done = tracker.onProgress(
        jobId = "job-prog-p2",
        kind = JobKind.ACCEPTANCE,
        attempt = 1,
        stepUpdates = listOf(JobStepUpdate("phase2_targets", "passed", durationMs = 700L, isLakeBuild = true)),
        nowSec = 4026L,
    ).first { it.key == "phase2_targets" }
    assertTrue(p2Done.status == "passed" && p2Done.progressCurrent == 1L && p2Done.progressTotal == 1L && p2Done.durationMs == 700L, "phase2_targets passed frozen 1/1")

    tracker.onAttemptRunning("job-prog-split", JobKind.SPLIT_TYPECHECK, 1, 4100L, 4101L)
    val splitAuditSteps = tracker.onProgress(
        jobId = "job-prog-split",
        kind = JobKind.SPLIT_TYPECHECK,
        attempt = 1,
        stepUpdates = listOf(
            JobStepUpdate("build_lib", "passed", durationMs = 300L, isLakeBuild = true),
            JobStepUpdate("axiom_audit", "running", "运行 SplitReductionAudit.lean"),
            JobStepUpdate("axiom_audit", "passed", "拆卡归约证明审计通过", durationMs = 150L),
        ),
        nowSec = 4105L,
    )
    assertTrue(splitAuditSteps.last().let { it.key == "axiom_audit" && it.status == "passed" && it.durationMs == 150L }, "SPLIT_TYPECHECK dynamically mounts axiom_audit")

    // 3. Finalize on PASSED, FAILED, CANCELLED & Requeue
    val passedSteps = JobAttemptProgressTracker.finalizeSteps(midSteps, JobState.PASSED, null, 1060L)
    assertTrue(passedSteps.all { it.status == "passed" || it.status == "skipped" }, "PASSED finalize completes running step")
    val passedUpload = passedSteps.first { it.key == "publish_cache" }
    assertTrue(passedUpload.progressCurrent == 2800L && passedUpload.progressTotal == 2800L, "publish_cache 2800/2800")

    val finalizedLake = JobAttemptProgressTracker.finalizeSteps(
        listOf(
            JobStepRecord("build_lib", "编译主库与目标契约", "running", "Foo · 已跳过 100 个缓存", 2L, 5L, "modules", 1000L, null, null),
            JobStepRecord("phase2_targets", "暂存目标验证", "running", "lake build 主库与目标契约", null, null, null, 1010L, null, null),
            JobStepRecord("build_lean", "目标文件编译", "running", "lake lean", null, null, null, 1020L, null, null),
        ),
        JobState.PASSED,
        null,
        1050L,
    )
    assertTrue(finalizedLake[0].progressCurrent == 2L && finalizedLake[0].progressTotal == 2L, "build_lib frozen 2/2")
    assertTrue(finalizedLake[1].progressCurrent == null && finalizedLake[1].detail == "全部命中缓存（无需重新编译）", "0-built phase2_targets all-cached")
    assertTrue(finalizedLake[2].progressCurrent == null && finalizedLake[2].detail == "lake lean", "lake lean kept")

    val failedSteps = JobAttemptProgressTracker.finalizeSteps(midSteps, JobState.FAILED, "Upload rejected", 1060L)
    assertTrue(failedSteps.any { it.key == "publish_cache" && it.status == "failed" }, "FAILED finalize")
    val cancelledSteps = JobAttemptProgressTracker.finalizeSteps(midSteps, JobState.CANCELLED, "User cancelled", 1060L)
    assertTrue(cancelledSteps.any { it.key == "publish_cache" && it.status == "cancelled" }, "CANCELLED finalize")
    val requeuedRetry = JobAttemptProgressTracker.finalizeRequeuedSteps(midSteps, "Worker OOM", nowSec = 1065L)
    assertTrue(requeuedRetry.any { it.key == "publish_cache" && it.status == "failed" && it.detail == "Worker OOM" }, "Requeue retry marks failed")

    val briefFromSteps = JobAttemptProgressTracker.activeStepBriefFromSteps(midSteps)
    assertTrue(
        briefFromSteps != null && briefFromSteps.label == "上传中央缓存" && briefFromSteps.progressTotal == 2800L && briefFromSteps.startedAt != null,
        "activeStepBriefFromSteps extracts running step & startedAt",
    )
    val sseEv = JobProgressSseEvent(
        jobId = "job-sse-1",
        attempt = 2,
        phase = "compiling",
        activeStepLabel = briefFromSteps?.label,
        activeStepProgressCurrent = briefFromSteps?.progressCurrent,
        activeStepProgressTotal = briefFromSteps?.progressTotal,
        activeStepProgressUnit = briefFromSteps?.progressUnit,
        activeStepStartedAt = briefFromSteps?.startedAt,
        steps = midSteps,
        hasNewLog = true,
    )
    val decodedSse = contentNegotiationJson.decodeFromString<JobProgressSseEvent>(contentNegotiationJson.encodeToString(sseEv))
    val emptyCountSseJson = contentNegotiationJson.encodeToString(JobProgressSseEvent("job-sse-2", 1, "compiling", activeStepLabel = "目标文件编译"))
    assertTrue(
        decodedSse.jobId == "job-sse-1" && decodedSse.attempt == 2 && decodedSse.hasNewLog &&
            decodedSse.activeStepStartedAt == briefFromSteps?.startedAt && decodedSse.steps.size == midSteps.size &&
            """"activeStepProgressCurrent":null""" in emptyCountSseJson && """"activeStepProgressTotal":null""" in emptyCountSseJson &&
            """"activeStepStartedAt":null""" in emptyCountSseJson,
        "JobProgressSseEvent JSON round-trip & explicit null encoding for SSE progress reset: $emptyCountSseJson",
    )
    println("[PASS] JobAttemptProgressTracker structured stepUpdates, Lake progress, job_progress SSE & finalization")
}

class UnitChecksTest {
    @Test fun sourceChecksMasking() = testSourceChecksMasking()
    @Test fun sourceChecksPrimeIdentifier() = testSourceChecksPrimeIdentifier()
    @Test fun sourceChecksRawStringAndGuillemet() = testSourceChecksRawStringAndGuillemet()
    @Test fun sourceChecksFormatInterpolationAndLineContinuation() = testSourceChecksFormatInterpolationAndLineContinuation()
    @Test fun fileUtilsPathSafety() = testFileUtilsPathSafety()
    @Test fun deleteRecursivelySafeSymlink() = testDeleteRecursivelySafeSymlink()
    @Test fun contentAddressedStore() = testContentAddressedStore()
    @Test fun contentAddressedStoreDeleteIfOlderThan() = testContentAddressedStoreDeleteIfOlderThan()
    @Test fun blobCacheVerifiedPut() = testBlobCacheVerifiedPut()
    @Test fun cardGraphValidator() = testCardGraphValidator()
    @Test fun cardGraphValidatorDirectoryOverlap() = testCardGraphValidatorDirectoryOverlap()
    @Test fun validateOwnedImplPathsRejectsNotesOnly() = testValidateOwnedImplPathsRejectsNotesOnly()
    @Test fun staticResolveFrontendRootDir() = testStaticResolveFrontendRootDir()
    @Test fun runtimeEnvHashAndLeanOnlyFilter() = testRuntimeEnvHashAndLeanOnlyFilter()
    @Test fun configLoaderSingleFileRoundTrip() = testConfigLoaderSingleFileRoundTrip()
    @Test fun buildSeedCacheCompatAndConcurrentRefcount() = testBuildSeedCacheCompatAndConcurrentRefcount()
    @Test fun mathlibLakefileAndToolchainHelpers() = testMathlibLakefileAndToolchainHelpers()
    @Test fun leanSourceIndexerCache() = testLeanSourceIndexerCache()
    @Test fun telemetryStoreDownsampling() = testTelemetryStoreDownsampling()
    @Test fun jobLogStoreUtf8Alignment() = testJobLogStoreUtf8Alignment()
    @Test fun wsJsonSealedPolymorphicRoundTrip() = testWsJsonSealedPolymorphicRoundTrip()
    @Test fun pass5SecurityGuards() = testPass5SecurityGuards()
    @Test fun systemSamplerMemoryParsing() = testSystemSamplerMemoryParsing()
    @Test fun systemSamplerNetworkParsing() = testSystemSamplerNetworkParsing()
    @Test fun workerServerUrls() = testWorkerServerUrls()
    @Test fun workerBundleAssembly() = testWorkerBundleAssembly()
    @Test fun windowsToolchainSupport() = testWindowsToolchainSupport()
    @Test fun maintenanceCardRules() = testMaintenanceCardRules()
    @Test fun projectCodeStatsLineCounter() = testProjectCodeStatsLineCounter()
    @Test fun macosLeanDeploymentTargetEnv() = testMacosLeanDeploymentTargetEnv()
    @Test fun toolchainManagerMathlibCacheHealthAndSelfHeal() = testToolchainManagerMathlibCacheHealthAndSelfHeal()
    @Test fun toolchainPackageStoreDeduplication() = testToolchainPackageStoreDeduplication()
    @Test fun activeSlotLoadBalancingAndThreadBudget() = testActiveSlotLoadBalancingAndThreadBudget()
    @Test fun workerHeartbeatTimeoutUnregisterAndClose() = testWorkerHeartbeatTimeoutUnregisterAndClose()
    @Test fun crossWorkerIncrementalArtifactSync() = testCrossWorkerIncrementalArtifactSync()
    @Test fun workerSyncCoordinatorCoalescingAndCancellation() = testWorkerSyncCoordinatorCoalescingAndCancellation()
    @Test fun workerSelfUpdateAndLauncherGuard() = testWorkerSelfUpdateAndLauncherGuard()
    @Test fun sharedDocsPolicyAndLiteratureSkill() = testSharedDocsPolicyAndLiteratureSkill()
    @Test fun panelRedesignDtosAndMonitorRanges() = testPanelRedesignDtosAndMonitorRanges()
    @Test fun projectDisplayOrdering() = testProjectDisplayOrdering()
    @Test fun interProjectDependenciesUnitChecks() = testInterProjectDependenciesUnitChecks()
    @Test fun projectRebuildJobKindAndPayload() = testProjectRebuildJobKindAndPayload()
    @Test fun jobAttemptProgressTracker() = testJobAttemptProgressTracker()
    @Test fun mcpServerBasics() = testMcpServerBasics()
    @Test fun workspaceVersionRouteIsolation() = testWorkspaceVersionRouteIsolation()
    @Test fun gitMirrorEndToEnd() = testGitMirrorEndToEnd()
    @Test fun sessionEndedAtUsesJdbcParameterBinding() = testSessionEndedAtUsesJdbcParameterBinding()
    @Test fun bug1MaintenanceStubValidationDoesNotThrowCallFinish() = testBug1MaintenanceStubValidation()
    @Test fun bug2McpSnakeCaseEmptyStringAndEnumDecoding() = testBug2McpSnakeCaseDecoding()
    @Test fun milestoneCardWorkflowAndIsolation() = testMilestoneCardWorkflowAndIsolation()
    @Test fun builtInAgentCryptoGuardSandboxAndProtocol() = checkBuiltInAgentCryptoGuardSandboxAndProtocol()
    @Test fun emailServiceAndVerificationCodeFlow() = testEmailServiceAndVerificationCodeFlow()
    @Test fun agentWhoAmIAndOptimizedCliOutputs() = testAgentWhoAmIAndOptimizedCliOutputs()
    @Test fun adminSystemSettingsHotReloadAndRedaction() = testAdminSystemSettingsHotReloadAndRedaction()
    @Test fun splitProofReductionAuditAndDomino() = testSplitProofReductionAuditAndDomino()
    @Test fun incrementalAxiomAudit() = testIncrementalAxiomAudit()
    @Test fun computeLeaderboardAggregation() = testComputeLeaderboardAggregation()
    @Test fun usageStatsAggregationAndWindowAlignment() = testUsageStatsAggregationAndWindowAlignment()
    @Test fun workerTokenAuthAndNodeConfig() = testWorkerTokenAuthAndNodeConfig()
}

private fun testIncrementalAxiomAudit() {
    val allowed = listOf("propext", "Classical.choice", "Quot.sound")
    val sampleScript = LeanImportsGenerator.generateIncrementalAxiomAuditLean(listOf(".lake/build/lib/Demo/A.olean"), allowed)
    assertTrue("readModuleData" in sampleScript && "region.free" in sampleScript && "foldConsts" in sampleScript && "allowOpaque := true" in sampleScript, "incremental audit must use readModuleData + foldConsts + allowOpaque + region.free")
    assertTrue("ofReduceBool" in sampleScript && "sorryAx" in sampleScript && "reduceBool" in sampleScript, "incremental audit must block forbidden external constants")

    val leanExe = listOf(
        File("../test/toolchain/lean-4.16.0-darwin_aarch64/bin/lean"),
        File(System.getProperty("user.home"), "voirilean-worker.noindex/runtime/toolchains/leanprover_lean4_v4.16.0/bin/lean"),
    ).firstOrNull { it.isFile && it.canExecute() } ?: return

    val tmp = Files.createTempDirectory("vl-unit-inc-audit").toFile()
    try {
        fun compileAndAudit(name: String, src: String): Pair<Int, String> {
            val leanFile = File(tmp, "$name.lean").apply { writeText(src) }
            val oleanFile = File(tmp, "$name.olean")
            val cProc = ProcessBuilder(leanExe.canonicalPath, "-o", oleanFile.canonicalPath, leanFile.canonicalPath)
                .directory(tmp).redirectErrorStream(true).start()
            val cOut = cProc.inputStream.bufferedReader().readText()
            assertTrue(cProc.waitFor() == 0 && oleanFile.isFile, "failed compiling $name.lean: $cOut")
            val auditFile = File(tmp, "Audit_$name.lean").apply {
                writeText(LeanImportsGenerator.generateIncrementalAxiomAuditLean(listOf(oleanFile.name), allowed))
            }
            val aProc = ProcessBuilder(leanExe.canonicalPath, auditFile.canonicalPath)
                .directory(tmp).redirectErrorStream(true).start()
            val aOut = aProc.inputStream.bufferedReader().readText()
            return aProc.waitFor() to aOut
        }
        val (okRc, okOut) = compileAndAudit("Clean", "theorem t_clean : ∀ P : Prop, P ∨ ¬P := Classical.em\n")
        assertTrue(okRc == 0 && "Axiom audit passed:" in okOut, "clean module must pass incremental audit: rc=$okRc out=$okOut")
        val cases = listOf(
            "Sorry" to "theorem t_sorry : False := by sorry\n" to "sorryAx",
            "Axiom" to "axiom bad_ax : False\ntheorem t_ax : False := bad_ax\n" to "Unapproved axiom",
            "NativeDecide" to "theorem t_nd : (1 + 1 == 2) = true := by native_decide\n" to "ofReduceBool",
            "Unsafe" to "unsafe def bad_unsafe : Nat := 0\n" to "Unapproved unsafe",
            "OpaqueSorry" to "opaque bad_opaque : False := sorry\n" to "sorryAx",
        )
        for ((pair, expected) in cases) {
            val (name, src) = pair
            val (rc, out) = compileAndAudit(name, src)
            assertTrue(rc != 0 && expected in out, "$name must be rejected with '$expected': rc=$rc out=$out")
        }
        println("[PASS] Incremental .olean axiom audit verified with real Lean 4 (clean + 5 cheat vectors)")
    } finally {
        FileUtils.deleteRecursivelySafe(tmp)
    }
}

private fun testWorkerSyncCoordinatorCoalescingAndCancellation() {
    val tmp = Files.createTempDirectory("vl-unit-sync-coord")
    try {
        val srcCache = BlobCache(tmp.resolve("src-blobs").toFile())
        val artCache = BlobCache(tmp.resolve("art-blobs").toFile())
        val payloads = (1..6).associate { i -> "blob-payload-$i".toByteArray(StandardCharsets.UTF_8).let { FileUtils.sha256Hex(it) to it } }
        val shas = payloads.keys.toList()
        val fetchCounts = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val manifestCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()
        val failOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val transport = object : WorkerTransport {
            override suspend fun send(frame: WorkerFrame): Boolean = true
            override suspend fun fetchSourceBlobs(sha256s: List<String>): List<Pair<String, ByteArray>> {
                gate.await()
                if (failOnce.compareAndSet(true, false)) error("injected transient failure")
                return sha256s.map { s ->
                    fetchCounts.computeIfAbsent(s) { java.util.concurrent.atomic.AtomicInteger(0) }.incrementAndGet()
                    s to payloads.getValue(s)
                }
            }
            override suspend fun fetchArtifactManifest(jobId: String, depProjectId: String?, depLeanRev: Long?): VerifiedArtifactManifestDto {
                delay(30)
                manifestCalls.incrementAndGet()
                return VerifiedArtifactManifestDto(ProjectId(depProjectId ?: "demo"), "compat-1", depLeanRev ?: 1L, emptyMap())
            }
        }
        runBlocking {
            val coord = WorkerSyncCoordinator(srcCache, artCache, concurrency = 2, manifestTtlMs = 5_000L)
            // 1. Overlapping jobs coalesce into 1 fetch per sha
            val j1 = launch { coord.ensureSourceBlobs(shas.take(3).map { it to 16L }, transport, { false }) }
            val j2 = launch { coord.ensureSourceBlobs(shas.subList(1, 4).map { it to 16L }, transport, { false }) }
            delay(40); gate.complete(Unit); j1.join(); j2.join()
            shas.take(4).forEach { s -> assertTrue(fetchCounts[s]?.get() == 1 && srcCache.hasBlob(s), "sha ${s.take(8)} single fetch & cached") }

            // 2. Cancel isolation: jobA cancel keeps shared blob for jobB and skips unstarted jobA-only blob
            val gate2 = CompletableDeferred<Unit>()
            val soloHub = BlobFetchHub(srcCache, concurrency = 1, maxBatchBlobs = 1)
            val fetched2 = java.util.concurrent.CopyOnWriteArrayList<String>()
            val fetch2: suspend (List<String>) -> List<Pair<String, ByteArray>> = { batch -> gate2.await(); fetched2.addAll(batch); batch.map { it to payloads.getValue(it) } }
            val jobA = launch { runCatching { soloHub.ensureBlobs(listOf(shas[4] to 16L, shas[5] to 16L), { false }, fetch2) } }
            val jobB = launch { soloHub.ensureBlobs(listOf(shas[4] to 16L), { false }, fetch2) }
            delay(40); jobA.cancel(); jobA.join(); gate2.complete(Unit); jobB.join()
            assertTrue(srcCache.hasBlob(shas[4]) && !srcCache.hasBlob(shas[5]) && shas[5] !in fetched2, "cancel isolation & unstarted skip")

            // 3. Failure clears inFlight so immediate retry succeeds
            failOnce.set(true)
            assertTrue(runCatching { coord.ensureSourceBlobs(listOf(shas[5] to 16L), transport, { false }) }.isFailure, "injected failure must propagate")
            coord.ensureSourceBlobs(listOf(shas[5] to 16L), transport, { false })
            assertTrue(srcCache.hasBlob(shas[5]), "retry after failure must succeed")

            // 4. Manifest singleflight + TTL cache + forceFresh
            val m1 = async { coord.fetchArtifactManifest("j1", "demo", transport) }
            val m2 = async { coord.fetchArtifactManifest("j2", "demo", transport) }
            assertTrue(m1.await() != null && m2.await() != null && manifestCalls.get() == 1, "manifest singleflight")
            coord.fetchArtifactManifest("j3", "demo", transport)
            assertTrue(manifestCalls.get() == 1, "manifest TTL cache hit")
            coord.fetchArtifactManifest("j4", "demo", transport, forceFresh = true)
            assertTrue(manifestCalls.get() == 2, "forceFresh bypasses cache")
        }
        println("[PASS] WorkerSyncCoordinator coalescing, cancel isolation, failure recovery & manifest singleflight")
    } finally {
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }
}

private fun testMcpServerBasics() {
    assertTrue(McpProtocol.negotiateVersion("2025-06-18") == "2025-06-18", "negotiate 2025-06-18")
    assertTrue(McpProtocol.negotiateVersion("2024-11-05") == "2024-11-05", "negotiate 2024-11-05")
    assertTrue(McpProtocol.negotiateVersion("2099-01-01") == McpProtocol.DEFAULT_VERSION, "fallback to default MCP version")

    val defs = McpToolSchemas.ALL_SPECS.map { it.toDefinition() }
    assertTrue(defs.size == 19, "expected 19 consolidated MCP tools, got ${defs.size}")
    assertTrue(defs.any { it.name == "submit_refutation" }, "MCP tools must expose submit_refutation")
    assertTrue(defs.map { it.name }.toSet().size == defs.size, "MCP tool names must be unique")
    val sensitive = setOf("create_card", "manage_shared_docs", "manage_dependencies")
    for (d in defs) {
        if (d.name in sensitive) {
            assertTrue(!d.annotations.readOnlyHint, "${d.name} must keep readOnlyHint=false")
        } else {
            assertTrue(d.annotations.readOnlyHint && !d.annotations.destructiveHint, "${d.name} must be low-risk (readOnlyHint=true, destructiveHint=false)")
        }
    }
    val submitTermSchema = defs.first { it.name == "submit_terminal" }.inputSchema.toString()
    assertTrue("src/Impl/MainTheorem.lean" !in submitTermSchema, "submit_terminal schema must not reference obsolete Scheme A path")
    assertTrue(defs.none { "additionalProperties" in it.inputSchema.toString() }, "MCP tool schemas must use [{path,content}] arrays instead of additionalProperties maps")
    val normArgs = McpService.normalizeFileLists(
        dataJson.parseToJsonElement("""{"review":"ok","stub_files":[{"path":"src/Demo/Impl/A.lean","content":"theorem a : True := trivial"}]}""") as kotlinx.serialization.json.JsonObject,
    )
    val decodedFinish = McpService.snakeMcpJson.decodeFromJsonElement(FinishRequest.serializer(), normArgs)
    assertTrue(decodedFinish.stubFiles == mapOf("src/Demo/Impl/A.lean" to "theorem a : True := trivial"), "normalizeFileLists must decode [{path,content}] into Map<String,String>")
    assertThrows<IllegalArgumentException>("duplicate path in file list must be rejected") {
        McpService.parseFileEntries("reduction_files", dataJson.parseToJsonElement("""[{"path":"a.lean","content":"1"},{"path":"a.lean","content":"2"}]"""))
    }
    assertThrows<IllegalArgumentException>("legacy object map for file list must be rejected") {
        McpService.parseFileEntries("stub_files", dataJson.parseToJsonElement("""{"a.lean":"1"}"""))
    }

    val tmp = Files.createTempDirectory("vl-unit-mcp-guides")
    try {
        val tplDir = tmp.toFile()
        WorkspaceZipBuilder().ensureTemplateDirPopulated(tplDir)
        val guides = McpService.listGuideFilesInDir(tplDir)
        assertTrue("AGENTS.md" in guides, "AGENTS.md must be listed in guides")
        assertTrue("skills/literature-aligned-planning/SKILL.md" in guides, "literature skill must be listed")
        assertTrue(guides.none { it.startsWith("scripts/") }, "scripts must not be listed in guides")
        val agentsObj = McpService.readGuideFileInDir(tplDir, "AGENTS.md", 1, 20)
        assertTrue(agentsObj["path"].toString().contains("AGENTS.md"), "readGuideFileInDir returns AGENTS.md")
        var blockedScript = false
        try {
            McpService.readGuideFileInDir(tplDir, "scripts/voirilean.py", null, null)
        } catch (_: IllegalArgumentException) {
            blockedScript = true
        }
        assertTrue(blockedScript, "readGuideFileInDir must reject non-.md/.json files like scripts/voirilean.py")
        var blockedTraversal = false
        try {
            McpService.readGuideFileInDir(tplDir, "../secret.md", null, null)
        } catch (_: IllegalArgumentException) {
            blockedTraversal = true
        }
        assertTrue(blockedTraversal, "readGuideFileInDir must reject path traversal")
    } finally {
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }

    val pubUrl = McpService.buildDocDownloadUrl("https://vl.example.com/", "demo", "docs/论文 & notes.pdf", mcpToken = null)
    assertTrue(
        pubUrl == "https://vl.example.com/api/project/doc/raw?projectId=demo&path=docs%2F%E8%AE%BA%E6%96%87%20%26%20notes.pdf",
        "public download URL mismatch: $pubUrl",
    )
    val privUrl = McpService.buildDocDownloadUrl("https://vl.example.com", "demo", "docs/paper.pdf", mcpToken = "tok123")
    assertTrue(
        privUrl == "https://vl.example.com/api/mcp/tok123/raw?projectId=demo&path=docs%2Fpaper.pdf",
        "mcp_token download URL mismatch: $privUrl",
    )
    println("[PASS] MCP protocol, 18-tool annotation matrix, safe guide reader & binary doc download links")
}

private fun testWorkspaceVersionRouteIsolation() {
    val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(ContentNegotiation) { json(contentNegotiationJson) }
        install(StatusPages) {
            exception<CallFinish> { call, cause ->
                cause.block(call)
            }
        }
        routing {
            route("work") {
                get("/workspace.zip") { call.respondText("zip-ok") }
                requireWorkspaceVersion({ 2 }) {
                    get("/me") { call.respondText("me-ok") }
                }
            }
        }
    }.start(wait = false)
    try {
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        fun getStatus(path: String, wsVersion: String? = null): Int {
            val conn = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            if (wsVersion != null) conn.setRequestProperty("X-Voirilean-Workspace-Version", wsVersion)
            return try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
        assertTrue(getStatus("/work/workspace.zip") == 200, "/work/workspace.zip without header must return 200")
        assertTrue(getStatus("/work/workspace.zip", "999") == 200, "/work/workspace.zip with stale version must return 200")
        assertTrue(getStatus("/work/me") == 426, "/work/me without header must return 426")
        assertTrue(getStatus("/work/me", "1") == 426, "/work/me with mismatched version must return 426")
        assertTrue(getStatus("/work/me", "abc") == 400, "/work/me with invalid header must return 400")
        assertTrue(getStatus("/work/me", "2") == 200, "/work/me with matching version must return 200")
        println("[PASS] CheckWorkspaceVersion route isolation keeps /work/workspace.zip exempt")
    } finally {
        server.stop(100, 500)
    }
}

private fun testGitMirrorEndToEnd() {
    val initCfg = GitMirrorService.validateAndMergeConfig(
        ProjectGitConfig(true, "main", "Voirilean Bot", "bot@example.com", listOf(GitRemoteConfig("origin", "https://github.com/org/repo.git", token = "ghp_secret_123456")))
    )
    assertTrue(initCfg.remotes.single().token == "ghp_secret_123456", "initial token must be saved")
    val view = initCfg.toView(ProjectGitState())
    assertTrue(view.config.remotes.single().hasToken && "ghp_secret_123456" !in dataJson.encodeToString(view), "view must never leak plaintext token")

    val keptCfg = GitMirrorService.validateAndMergeConfig(
        ProjectGitConfig(true, "main", "Voirilean Bot", "bot@example.com", listOf(GitRemoteConfig("origin", "https://github.com/org/repo.git", "release"))),
        existing = initCfg,
    )
    assertTrue(keptCfg.remotes.single().token == "ghp_secret_123456", "omitting token must preserve existing secret")
    val clearedCfg = GitMirrorService.validateAndMergeConfig(
        ProjectGitConfig(true, "main", "Voirilean Bot", "bot@example.com", listOf(GitRemoteConfig("origin", "https://github.com/org/repo.git", clearToken = true))),
        existing = keptCfg,
    )
    assertTrue(clearedCfg.remotes.single().token == null, "clearToken=true must wipe stored token")

    listOf(
        ProjectGitConfig(true, "-bad-branch"),
        ProjectGitConfig(true, "a..b"),
        ProjectGitConfig(true, "main", "Bot", "not-an-email"),
        ProjectGitConfig(true, "main", remotes = listOf(GitRemoteConfig("origin", "http://example.com/a.git"))),
        ProjectGitConfig(true, "main", remotes = listOf(GitRemoteConfig("origin", "file:///etc/passwd"))),
        ProjectGitConfig(true, "main", remotes = listOf(GitRemoteConfig("origin", "https://user:pass@github.com/org/repo.git"))),
        ProjectGitConfig(true, "main", remotes = listOf(GitRemoteConfig("origin", "https://github.com/a/b.git"), GitRemoteConfig("Origin", "https://github.com/c/d.git"))),
    ).forEach { bad ->
        assertThrows<IllegalArgumentException>("invalid config must be rejected: $bad") { GitMirrorService.validateAndMergeConfig(bad) }
    }

    val tmp = Files.createTempDirectory("vl-unit-git-mirror").toFile()
    try {
        val repoDir = File(tmp, "mirror")
        val bare1 = File(tmp, "bare1.git").apply { mkdirs() }
        val bare2 = File(tmp, "bare2.git").apply { mkdirs() }
        assertTrue(ProcessRunner.runQuick(listOf("git", "init", "--bare", bare1.absolutePath), 15).exitCode == 0, "init bare1")
        assertTrue(ProcessRunner.runQuick(listOf("git", "init", "--bare", bare2.absolutePath), 15).exitCode == 0, "init bare2")

        val blobs = linkedMapOf<String, ByteArray>()
        fun blob(text: String) = text.toByteArray(Charsets.UTF_8).let { b ->
            val sha = FileUtils.sha256Hex(b); blobs[sha] = b; FileEntry(sha, b.size.toLong())
        }
        val lakefile = "name = \"demo\"\n[[require]]\nname = \"dep_a\"\npath = \".voirilean-deps/dep-a\"\n"
        val manifest1 = mapOf(
            "lakefile.toml" to blob(lakefile),
            "src/Demo/Impl/A.lean" to blob("theorem a : True := trivial\n"),
            "src/Demo/Impl/Old.lean" to blob("theorem old : True := trivial\n"),
            ".voirilean-deps/dep-a/src/DepA.lean" to blob("def depA := 1\n"),
            ".deps/dep-a/OVERVIEW.md" to blob("# virtual\n"),
        )
        val cfg = GitMirrorService.validateAndMergeConfig(
            ProjectGitConfig(
                enabled = true,
                remotes = listOf(
                    GitRemoteConfig("bare1", bare1.absolutePath),
                    GitRemoteConfig("bare2", bare2.absolutePath, "mirror-main"),
                    GitRemoteConfig("broken", File(tmp, "does-not-exist.git").absolutePath, token = "super_secret_tok_999"),
                ),
            ),
            allowLocalBareRemote = true,
        )

        runBlocking {
            GitMirrorService.syncWorktree(repoDir, manifest1) { blobs.getValue(it) }
            val sha1 = GitMirrorService.commitWorktree(repoDir, cfg, "feat(C01): prove A (rev #1)", "Looks good", "Alice", "alice@example.com")
            assertTrue(!sha1.isNullOrBlank(), "commit 1 must produce SHA")
            assertTrue(".voirilean-deps/dep-a" in File(repoDir, "lakefile.toml").readText(), "lakefile.toml must preserve .voirilean-deps require")
            assertTrue(!File(repoDir, ".voirilean-deps").exists() && !File(repoDir, ".deps").exists(), "internal dep dirs must NOT be synced")
            val lsFiles = ProcessRunner.runQuick(listOf("git", "-C", repoDir.absolutePath, "ls-files"), 15).outputTail
            assertTrue("lakefile.toml" in lsFiles && "src/Demo/Impl/A.lean" in lsFiles && ".voirilean-deps" !in lsFiles, "ls-files mismatch: $lsFiles")
            val fmt = ProcessRunner.runQuick(listOf("git", "-C", repoDir.absolutePath, "log", "-1", "--format=%an <%ae> | %cn <%ce>"), 15).outputTail.trim()
            assertTrue(fmt == "Alice <alice@example.com> | Voirilean <voirilean@localhost>", "unexpected author/committer: $fmt")

            // Incremental prune removes deleted files without touching .git
            GitMirrorService.syncWorktree(repoDir, manifest1 - "src/Demo/Impl/Old.lean") { blobs.getValue(it) }
            val sha2 = GitMirrorService.commitWorktree(repoDir, cfg, "chore: remove Old (rev #2)", null, "Voirilean", "voirilean@localhost")
            assertTrue(!sha2.isNullOrBlank() && sha2 != sha1 && !File(repoDir, "src/Demo/Impl/Old.lean").exists(), "incremental prune must commit deletion")

            val p1 = GitMirrorService.pushRemote(repoDir, cfg, cfg.remotes[0])
            val p2 = GitMirrorService.pushRemote(repoDir, cfg, cfg.remotes[1])
            val p3 = GitMirrorService.pushRemote(repoDir, cfg, cfg.remotes[2])
            assertTrue(p1.isSuccess && p2.isSuccess && p3.isFailure, "healthy remotes must push & broken must fail: p1=$p1 p2=$p2 p3=$p3")
            val b1 = ProcessRunner.runQuick(listOf("git", "-C", bare1.absolutePath, "rev-parse", "refs/heads/main"), 15).outputTail.trim()
            val b2 = ProcessRunner.runQuick(listOf("git", "-C", bare2.absolutePath, "rev-parse", "refs/heads/mirror-main"), 15).outputTail.trim()
            assertTrue(b1 == sha2 && b2 == sha2, "both bare remotes must match sha2=$sha2 (b1=$b1, b2=$b2)")

            val redacted = GitMirrorService.redactSecrets("fatal: auth failed for super_secret_tok_999", listOf("super_secret_tok_999"))
            assertTrue("super_secret_tok_999" !in redacted && "***" in redacted, "secret must be redacted")
        }
        println("[PASS] GitMirrorService validation, incremental sync, lakefile .voirilean-deps preservation & multi-remote bare push")
    } finally {
        FileUtils.deleteRecursivelySafe(tmp)
    }
}

private fun testSessionEndedAtUsesJdbcParameterBinding() {
    assertTrue(
        Sessions.SessionTable.endedAt.columnType::class == Sessions.SessionTable.createdAt.columnType::class,
        "endedAt and createdAt must share identical KotlinInstantColumnType binding",
    )
    val dao = Sessions()
    val sid = SessionId("sess-mem-exp")
    val t0 = Instant.parse("2026-12-23T01:00:00Z")
    val t1 = Instant.parse("2026-12-23T02:00:00Z")
    val t2 = Instant.parse("2026-12-23T03:00:00Z")
    assertTrue(dao.expiresAtOf(sid, t0) == t0, "absent session must initialize in-memory grace deadline")
    assertTrue(dao.expiresAtOf(sid, t1) == t0, "existing deadline must be preserved on read")
    dao.touchActivity(sid, t1)
    assertTrue(dao.expiresAtOf(sid, t2) == t1, "touchActivity must update in-memory deadline")
    dao.clearExpiry(sid)
    assertTrue(dao.expiresAtOf(sid, t2) == t2, "clearExpiry must remove in-memory deadline")
    println("[PASS] Sessions.endedAt shares KotlinInstantColumnType & in-memory expiry tracker works")
}

private fun testBug1MaintenanceStubValidation() {
    val existing = setOf("src/Demo/Impl/Existing.lean", "src/Demo/Specs/Base.lean")
    val overlay = setOf("src/Demo/Impl/Edited.lean")
    val ok = CardGraphValidator.validateStubFiles(
        moduleRoot = "Demo",
        existingMainlinePaths = existing,
        stubFiles = mapOf("src/Demo/Impl/NewStub.lean" to "theorem t : True := trivial\n"),
        forbidKeys = overlay,
        forbidExistingMainline = true,
    )
    assertTrue(ok.keys == setOf("src/Demo/Impl/NewStub.lean"), "valid maintenance stub must pass")

    assertThrows<IllegalArgumentException>("existing mainline stub must throw IllegalArgumentException (not CallFinish)") {
        CardGraphValidator.validateStubFiles(
            moduleRoot = "Demo",
            existingMainlinePaths = existing,
            stubFiles = mapOf("src/Demo/Impl/Existing.lean" to "theorem x : True := trivial\n"),
            forbidKeys = overlay,
            forbidExistingMainline = true,
        )
    }
    assertThrows<IllegalArgumentException>("overlay-colliding stub must throw IllegalArgumentException (not CallFinish)") {
        CardGraphValidator.validateStubFiles(
            moduleRoot = "Demo",
            existingMainlinePaths = existing,
            stubFiles = mapOf("src/Demo/Impl/Edited.lean" to "theorem x : True := trivial\n"),
            forbidKeys = overlay,
            forbidExistingMainline = true,
        )
    }
    println("[PASS] Bug #1: maintenance stub validation uses IllegalArgumentException/Result instead of HTTP CallFinish")
}

private fun testBug2McpSnakeCaseDecoding() {
    val emptyWrite = McpService.snakeMcpJson.decodeFromString<WriteFileRequest>(
        """{"path":"src/Demo/Impl/Empty.lean","content":"","expected_sha256":"abc123"}""",
    )
    assertTrue(
        emptyWrite.path == "src/Demo/Impl/Empty.lean" && emptyWrite.content == "" && emptyWrite.expectedSha256 == "abc123",
        "write_file must allow empty content and decode expected_sha256",
    )

    val emptyReplace = McpService.snakeMcpJson.decodeFromString<ReplaceFileRequest>(
        """{"path":"src/Demo/Impl/A.lean","old_text":"-- remove me\n","new_text":"","replace_all":true}""",
    )
    assertTrue(emptyReplace.oldText == "-- remove me\n" && emptyReplace.newText == "" && emptyReplace.replaceAll, "replace_in_file must allow empty new_text")

    val giveUp = McpService.snakeMcpJson.decodeFromString<GiveUpRequest>(
        """{"reason_type":"invalid_statement","reason":"missing hypothesis","evidence":"counterexample n=0"}""",
    )
    assertTrue(giveUp.reasonType == GiveUpReason.INVALID_STATEMENT && giveUp.evidence == "counterexample n=0", "give_up must decode lowercase snake_case enum")

    val createCard = McpService.snakeMcpJson.decodeFromString<AdminCreateCardRequest>(
        """{"project_id":"demo","code":"FIX_1","title":"Fix","kind":"maintenance","owned_paths":["src/Targets/C01.lean"],"depends_on":["C00"]}""",
    )
    assertTrue(
        createCard.projectId == ProjectId("demo") &&
            createCard.kind == CardKind.MAINTENANCE &&
            createCard.ownedPaths == listOf("src/Targets/C01.lean") &&
            createCard.dependsOn == listOf("C00"),
        "admin create card snake_case decoding mismatch: $createCard",
    )
    println("[PASS] Bug #2: McpService.snakeMcpJson decodes empty content/new_text & case-insensitive enums")
}

private fun testMilestoneCardWorkflowAndIsolation() {
    val now = Clock.System.now()
    val pid = ProjectId("demo")
    fun card(code: String, kind: CardKind, status: CardStatus, deps: List<String> = emptyList()) = CardRecord(
        id = CardId.of(pid, code), projectId = pid, code = code, title = code, kind = kind, status = status,
        priority = 100, description = "", dependsOn = deps,
        ownedPaths = if (kind == CardKind.SPEC) listOf("src/Demo/Specs/$code.lean", "notes/$code.tex") else listOf("src/Demo/Impl/$code.lean", "notes/$code.tex"),
        targetCode = if (kind == CardKind.GENESIS) null else "example : True := trivial",
        splitDepth = 1, createdBySplitId = null, reviewSummary = null, completedAt = null, updatedAt = now,
    )
    assertTrue(card("M01", CardKind.MILESTONE, CardStatus.READY).derivedGroup == "MS", "MILESTONE derivedGroup must be MS")
    assertTrue(
        CardGraphValidator.validateOwnedPaths(listOf("src/Demo/Impl/Phase1"), "M01", CardKind.MILESTONE, "Demo") == listOf("src/Demo/Impl/Phase1", "notes/M01.tex"),
        "MILESTONE ownedPaths must allow Impl/ and auto-append note",
    )
    assertThrows<IllegalArgumentException>("MILESTONE must reject Specs/ ownedPath") {
        CardGraphValidator.validateOwnedPaths(listOf("src/Demo/Specs/Bad.lean"), "M01", CardKind.MILESTONE, "Demo")
    }

    // Split permission matrix: GENESIS -> MILESTONE+SPEC, MILESTONE -> SPEC+PROOF, forbid nested/non-GENESIS MILESTONE
    val genSplit = SplitCardRequest(
        children = listOf(
            SplitChildSpec("S01", "Spec", CardKind.SPEC, 10, "", emptyList(), listOf("src/Demo/Specs/P1.lean"), "example : True := trivial"),
            SplitChildSpec("M01", "Milestone", CardKind.MILESTONE, 20, "", listOf("S01"), listOf("src/Demo/Impl/Phase1"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("M01"),
    )
    assertTrue(validateSplitHelper("demo", "GENESIS", CardKind.GENESIS, req = genSplit).children.map { it.kind } == listOf(CardKind.SPEC, CardKind.MILESTONE), "GENESIS -> SPEC+MILESTONE")

    val msSplit = SplitCardRequest(
        children = listOf(
            SplitChildSpec("MS1", "Local Spec", CardKind.SPEC, 10, "", emptyList(), listOf("src/Demo/Specs/Local.lean"), "example : True := trivial"),
            SplitChildSpec("P01", "Proof", CardKind.PROOF, 10, "", listOf("MS1"), listOf("src/Demo/Impl/P01.lean"), "example : True := trivial"),
        ),
        rewireParentDependsOn = listOf("P01"),
    )
    assertTrue(validateSplitHelper("demo", "M01", CardKind.MILESTONE, req = msSplit).children.size == 2, "MILESTONE -> SPEC+PROOF")

    val badNestedMs = SplitCardRequest(
        children = listOf(SplitChildSpec("M02", "Nested", CardKind.MILESTONE, 10, "", emptyList(), listOf("src/Demo/Impl/M02.lean"), "example : True := trivial")),
        rewireParentDependsOn = listOf("M02"),
    )
    for (pk in listOf(CardKind.MILESTONE, CardKind.SPEC, CardKind.PROOF, CardKind.TERMINAL)) {
        assertThrows<IllegalArgumentException>("$pk must not split MILESTONE") { validateSplitHelper("demo", "P", pk, req = badNestedMs) }
    }

    // Parallel milestone failure isolation via computeDeadOutgoingVoidedCodes
    val parallelCards = listOf(
        card("GENESIS", CardKind.GENESIS, CardStatus.BLOCKED, listOf("M03", "M04")),
        card("S01", CardKind.SPEC, CardStatus.READY),
        card("M03", CardKind.MILESTONE, CardStatus.ERROR, listOf("S01")),
        card("M04", CardKind.MILESTONE, CardStatus.ACTIVE),
    )
    val voided = CardGraphValidator.computeDeadOutgoingVoidedCodes(parallelCards)
    assertTrue(voided.keys == setOf("S01") && voided["S01"] == listOf("M03"), "failing M03 must only cascade S01 and spare sibling M04: $voided")
    assertTrue(CardStatus.ERROR.isDependencySatisfied(), "single failed milestone satisfies GENESIS dep for wake-up")

    // Rolling back TERMINAL never voids completed MILESTONE
    val termRollback = listOf(
        card("GENESIS", CardKind.GENESIS, CardStatus.READY, listOf("M01")),
        card("M01", CardKind.MILESTONE, CardStatus.COMPLETED),
        card("TERMINAL", CardKind.TERMINAL, CardStatus.CANCELED, listOf("M01")),
    )
    assertTrue(CardGraphValidator.computeDeadOutgoingVoidedCodes(termRollback).isEmpty(), "COMPLETED MILESTONE must survive TERMINAL rollback")

    // MCP schema & workspace template include MILESTONE
    val cardReadSchema = McpToolSchemas.ALL_SPECS.first { it.name == "card_read" }.toDefinition().inputSchema.toString()
    assertTrue("MILESTONE" in cardReadSchema, "MCP card_read schema must include MILESTONE")
    val tmp = Files.createTempDirectory("vl-unit-ms-tpl").toFile()
    try {
        WorkspaceZipBuilder().ensureTemplateDirPopulated(tmp)
        assertTrue(File(tmp, "templates/genesis-split-milestone.example.json").readText().contains("\"kind\": \"MILESTONE\""), "milestone template must exist")
        assertTrue("MILESTONE" in File(tmp, "skills/genesis-formalization/SKILL.md").readText(), "genesis skill must document MILESTONE")
    } finally {
        FileUtils.deleteRecursivelySafe(tmp)
    }
    println("[PASS] MILESTONE card workflow, split matrix, parallel failure isolation & workspace template")
}

private fun checkBuiltInAgentCryptoGuardSandboxAndProtocol() {
    // 1. AgentCrypto AES-256-GCM round-trip, unique IVs, key validation, masking & redaction
    val keyB64 = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() })
    val ct1 = AgentCrypto.encrypt("sk-live-secret-9999", keyB64)
    val ct2 = AgentCrypto.encrypt("sk-live-secret-9999", keyB64)
    assertTrue(ct1.startsWith("v1:") && ct1 != ct2, "AES-GCM must produce versioned ciphertexts with random IVs")
    assertTrue(AgentCrypto.decrypt(ct1, keyB64) == "sk-live-secret-9999", "decrypt must recover plaintext")
    assertTrue(AgentCrypto.decrypt(ct2, keyB64) == "sk-live-secret-9999", "second ciphertext must decrypt cleanly")
    assertThrows<IllegalArgumentException>("short key must fail") {
        AgentCrypto.encrypt("abc", java.util.Base64.getEncoder().encodeToString(ByteArray(16)))
    }
    assertTrue(AgentCrypto.maskApiKey("sk-1234567890abcd") == "sk-12...abcd", "maskApiKey format")
    assertTrue(AgentCrypto.redactSecrets("err key=sk-secret123456!", listOf("sk-secret123456")) == "err key=***!", "redactSecrets")
    assertTrue(AgentCrypto.constantTimeEquals("abc", "abc") && !AgentCrypto.constantTimeEquals("abc", "abd"), "constantTimeEquals")

    // 2. AgentUrlGuard SSRF checks
    for (bad in listOf(
        "http://api.openai.com/v1",
        "https://localhost/v1",
        "https://127.0.0.1/v1",
        "https://10.0.0.1/v1",
        "https://169.254.169.254/latest/meta-data",
        "https://[::1]/v1",
        "https://user:pass@api.openai.com/v1",
    )) {
        assertThrows<IllegalArgumentException>("SSRF guard must block $bad") {
            AgentUrlGuard.validateUrl(bad, allowPrivate = false)
        }
    }
    val publicResolver: (String) -> Array<java.net.InetAddress> = { arrayOf(java.net.InetAddress.getByName("93.184.216.34")) }
    assertTrue(
        AgentUrlGuard.validateUrl("https://api.example.com/v1", allowPrivate = false, resolver = publicResolver) == "https://api.example.com/v1",
        "valid public https URL must pass",
    )
    assertTrue(
        AgentUrlGuard.validateUrl("http://127.0.0.1:11434/v1", allowPrivate = true) == "http://127.0.0.1:11434/v1",
        "private http URL must pass when allowPrivate=true",
    )

    // 3. Standard workspace ZIP accepts ephemeral per-run agt_ token (reusing voirilean.py unmodified)
    val tmp = Files.createTempDirectory("vl-unit-agent-sbx").toFile()
    try {
        val tplDir = File(tmp, "tpl")
        val builder = WorkspaceZipBuilder()
        builder.ensureTemplateDirPopulated(tplDir)
        val zipBytes = builder.buildZipForCredentials("alice", "agt_testtoken123", "https://vl.example.com", tplDir, workspaceVersion = 1)
        val entries = linkedMapOf<String, String>()
        java.util.zip.ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                if (!e.isDirectory) entries[e.name] = zis.readAllBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue("agt_testtoken123" in (entries[".voirilean/credentials.json"] ?: ""), "sandbox ZIP credentials.json must embed ephemeral agt_ run token")
        assertTrue("scripts/voirilean.py" in entries, "sandbox ZIP must include standard voirilean.py")

        // 3b. Same-run resume DTOs, remainingDurationMs & autoResumeOnRestart config default
        val baseNow = kotlinx.datetime.Instant.fromEpochSeconds(1_700_000_000L)
        val pausedRun = AgentRunSummary(
            id = "run-1", userId = UserId(1), status = AgentRunStatus.STOPPED,
            maxCards = 10, cardsCompleted = 4, maxDurationMinutes = 60, elapsedMs = 20 * 60_000L,
            startedAt = baseNow, createdAt = baseNow,
            rounds = listOf(AgentRunRoundMeta(round = 5, cardCode = "C05", workerNodeId = "node-a", status = "INTERRUPTED")),
        )
        assertTrue(pausedRun.remainingDurationMs(baseNow) == 40 * 60_000L, "paused run remainingDurationMs must deduct elapsedMs only")
        val activeRun = pausedRun.copy(status = AgentRunStatus.RUNNING, startedAt = baseNow)
        assertTrue(activeRun.remainingDurationMs(kotlinx.datetime.Instant.fromEpochSeconds(1_700_000_600L)) == 30 * 60_000L, "active run remainingDurationMs must deduct elapsedMs + live segment")
        assertTrue(dev.voirilyn.voirilean.config.AgentCentralConfig().autoResumeOnRestart, "autoResumeOnRestart must default true")
        val resumeReqJson = dataJson.encodeToString(ResumeAgentRunRequest(workerNodeId = "node-b"))
        assertTrue(""""workerNodeId":"node-b"""" in resumeReqJson, "ResumeAgentRunRequest serialization")
        val roundJson = dataJson.encodeToString(pausedRun.rounds.first())
        assertTrue(""""workerNodeId":"node-a"""" in roundJson && """"status":"INTERRUPTED"""" in roundJson, "AgentRunRoundMeta workerNodeId & INTERRUPTED serialization")

        // 4. All 6 new sandbox WorkerFrames + CentralWelcome.activeSandboxIds serialization round-trip
        val frames: List<WorkerFrame> = listOf(
            WorkerFrame.CentralWelcome(
                nodeId = "n1",
                config = WorkerFrame.CentralConfigUpdate(
                    true, 2, false, true, false, false, allowAgentSandbox = true, agentSandboxSlots = 2,
                    capacity = WorkerCapacityConfig(memoryFraction = 0.85, remoteCacheSyncMinGapModules = 3),
                ),
                heartbeatIntervalSeconds = 15L,
                activeSandboxIds = listOf("sbx1", "sbx2"),
            ),
            WorkerFrame.CentralSandboxOpen("sbx1", "req1", runToken = "agt_testtoken123", maxLifetimeSec = 3600),
            WorkerFrame.WorkerSandboxOpenAck("sbx1", "req1", ok = true),
            WorkerFrame.CentralSandboxToolReq("sbx1", "req2", op = "EXEC", command = "echo hi", timeoutSec = 30),
            WorkerFrame.WorkerSandboxToolResp("sbx1", "req2", ok = true, contentText = "hi\n", exitCode = 0),
            WorkerFrame.CentralSandboxClose("sbx1", reason = "done"),
            WorkerFrame.WorkerSandboxClosed("sbx1", reason = "done"),
        )
        for (f in frames) {
            val encoded = wsJson.encodeToString(WorkerFrame.serializer(), f)
            val decoded = wsJson.decodeFromString(WorkerFrame.serializer(), encoded)
            assertTrue(decoded == f, "WorkerFrame round-trip failed for ${f.javaClass.simpleName}")
        }

        // 5. Anti-Docker-leak flags, /tmp bind mount, sandbox path resolution & self-reaping watchdog entrypoint verification
        val wsDir = File(tmp, "ws").apply { mkdirs() }
        val tmpMountDir = File(tmp, "tmp").apply { mkdirs() }
        val brDir = File(tmp, "br").apply { mkdirs() }
        val args = AgentSandboxManager.buildDockerRunArgs(
            containerName = "vl-sbx-test1234-sbx1",
            instanceKey = "test12345678",
            sandboxId = "sbx1",
            workspaceDir = wsDir,
            tmpDir = tmpMountDir,
            bridgeDir = brDir,
            dockerImage = "voirilean-agent-sandbox:latest",
            memoryMb = 1536,
            cpuCores = 1.5,
            pidsLimit = 256,
            maxLifetimeSec = 3600,
        )
        assertTrue("--rm" in args && "--read-only" !in args, "Docker sandbox must enforce --rm without --read-only")
        assertTrue("--cap-drop=ALL" in args && "--security-opt=no-new-privileges" in args, "Docker sandbox must drop all caps")
        assertTrue("${tmpMountDir.absolutePath}:/tmp:rw" in args && "--tmpfs" !in args, "Docker sandbox must bind-mount host tmpDir to /tmp:rw")
        assertTrue("voirilean.managed=true" in args && "voirilean.owner=test12345678" in args, "Docker sandbox must set owner labels")
        assertTrue("${brDir.absolutePath}:/run/vl-bridge:ro" in args, "Bridge mount must be read-only")
        assertTrue("/run/vl-bridge/alive" in AgentSandboxManager.WATCHDOG_ENTRYPOINT, "Watchdog must monitor /run/vl-bridge/alive")

        // 5b. Sandbox path resolution: allow relative, ./, .., /workspace/..., /tmp/... while blocking host/symlink escape
        val (wsBase1, wsFile1) = AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "/workspace/a/../AGENTS.md")
        assertTrue(wsBase1 == wsDir && wsFile1 == File(wsDir.canonicalFile, "AGENTS.md"), "Absolute /workspace path must map to workspaceDir")
        val (wsBase2, wsFile2) = AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "./foo/bar.lean")
        assertTrue(wsBase2 == wsDir && wsFile2 == File(wsDir.canonicalFile, "foo/bar.lean"), "Relative ./ path must map to workspaceDir")
        val (tmpBase1, tmpFile1) = AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "/tmp/chk4.out")
        assertTrue(tmpBase1 == tmpMountDir && tmpFile1 == File(tmpMountDir.canonicalFile, "chk4.out"), "Absolute /tmp path must map to tmpDir")
        val (tmpBase2, tmpFile2) = AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "../tmp/sub/x.txt")
        assertTrue(tmpBase2 == tmpMountDir && tmpFile2 == File(tmpMountDir.canonicalFile, "sub/x.txt"), "Normalized ../tmp path must map to tmpDir")
        for (bad in listOf("/etc/passwd", "/workspace/../../etc/passwd", "/workspace2/a", "/tmp", "/workspace")) {
            assertThrows<IllegalArgumentException>("Path '$bad' must be rejected") {
                AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, bad)
            }
        }
        val outsideFile = File(tmp, "host-secret.txt").apply { writeText("secret") }
        val escLink = File(wsDir, "esc-link.txt").toPath()
        val brokenLink = File(wsDir, "broken-link.txt").toPath()
        Files.createSymbolicLink(escLink, outsideFile.toPath())
        Files.createSymbolicLink(brokenLink, File(tmp, "nonexistent-host.txt").toPath())
        assertThrows<IllegalArgumentException>("Symlink escaping sandbox must be rejected") {
            AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "esc-link.txt")
        }
        assertThrows<IllegalArgumentException>("Broken symlink must be rejected") {
            AgentSandboxManager.resolveSandboxPath(wsDir, tmpMountDir, "broken-link.txt")
        }

        // 6. AgentSandboxManager runtime configure + closeAll idempotency + JSONL tail/reverse pagination
        val sbxMgr = AgentSandboxManager(customRoot = File(tmp, "sbx-root"))
        sbxMgr.configure(true, 4, memMb = 4096, cpus = 4.0, pids = 512)
        assertTrue(
            sbxMgr.sandboxEnabled && sbxMgr.maxSlots == 4 && sbxMgr.memoryMb == 4096 && sbxMgr.cpuCores == 4.0 && sbxMgr.pidsLimit == 512,
            "AgentSandboxManager.configure must update runtime sandboxEnabled, maxSlots, memoryMb, cpuCores & pidsLimit",
        )
        sbxMgr.close("nonexistent-sbx", "test_race")
        sbxMgr.closeAll("unit_test_cleanup")
        sbxMgr.closeAll("unit_test_idempotent")

        val jsonlFile = File(tmp, "trace.jsonl")
        val traceLines = (1..10).map { i ->
            dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson.encodeToString(
                dev.voirilyn.voirilean.dataClass.AgentRunEventDto.serializer(),
                dev.voirilyn.voirilean.dataClass.AgentRunEventDto(seq = i.toLong(), ts = 1000L + i, type = "assistant", text = "第 $i 条消息"),
            )
        }
        jsonlFile.writeText(traceLines.joinToString("\n") + "\n", Charsets.UTF_8)
        val tail1 = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = null, limit = 4, isActive = false)
        assertTrue(tail1.events.map { it.seq } == listOf(7L, 8L, 9L, 10L) && tail1.hasMoreEarlier && tail1.eof, "tail1 must return events 7..10")
        val tail2 = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = tail1.earliestOffset, limit = 4, isActive = false)
        assertTrue(tail2.events.map { it.seq } == listOf(3L, 4L, 5L, 6L) && tail2.hasMoreEarlier, "tail2 must return events 3..6")
        val tail3 = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = tail2.earliestOffset, limit = 4, isActive = false)
        assertTrue(tail3.events.map { it.seq } == listOf(1L, 2L) && !tail3.hasMoreEarlier && tail3.earliestOffset == 0L, "tail3 must return events 1..2 with hasMoreEarlier=false")
        val fwd = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = tail1.earliestOffset, before = null, limit = 10, isActive = false)
        assertTrue(fwd.events.map { it.seq } == listOf(7L, 8L, 9L, 10L) && fwd.eof, "forward slice from earliestOffset must return 7..10")
        // Bounded per-round byte-range slicing (round 1 = events 1..6, round 2 = events 7..10)
        val roundSplitOff = tail1.earliestOffset
        val r1Tail = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = null, limit = 3, isActive = false, minOffset = 0L, maxOffset = roundSplitOff)
        assertTrue(r1Tail.events.map { it.seq } == listOf(4L, 5L, 6L) && r1Tail.hasMoreEarlier && r1Tail.eof, "round 1 tail must return 4..6")
        val r1Prev = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = r1Tail.earliestOffset, limit = 10, isActive = false, minOffset = 0L, maxOffset = roundSplitOff)
        assertTrue(r1Prev.events.map { it.seq } == listOf(1L, 2L, 3L) && !r1Prev.hasMoreEarlier, "round 1 earlier page must return 1..3")
        val r2Tail = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = null, before = null, limit = 10, isActive = false, minOffset = roundSplitOff, maxOffset = jsonlFile.length())
        assertTrue(r2Tail.events.map { it.seq } == listOf(7L, 8L, 9L, 10L) && !r2Tail.hasMoreEarlier && r2Tail.earliestOffset == roundSplitOff, "round 2 tail must clamp at roundSplitOff")
        val r1Fwd = dev.voirilyn.voirilean.agent.AgentRunService.readJsonlSlice(jsonlFile, "r1", offset = 0L, before = null, limit = 20, isActive = false, minOffset = 0L, maxOffset = roundSplitOff)
        assertTrue(r1Fwd.events.map { it.seq } == listOf(1L, 2L, 3L, 4L, 5L, 6L) && r1Fwd.eof, "round 1 forward slice must stop at roundSplitOff")
        val sseSample = dev.voirilyn.voirilean.plugin.contentNegotiation.dataJson.encodeToString(
            dev.voirilyn.voirilean.dataClass.AgentRunStepSseEvent.serializer(),
            dev.voirilyn.voirilean.dataClass.AgentRunStepSseEvent(
                runId = "r1", status = dev.voirilyn.voirilean.dataClass.AgentRunStatus.WAITING,
                stepCount = 1, cardsCompleted = 0, promptTokens = 10, completionTokens = 5, cachedTokens = 0,
                cacheWriteTokens = 0, contextTokens = 0,
                rounds = listOf(dev.voirilyn.voirilean.dataClass.AgentRunRoundMeta(round = 1, projectId = "p1", cardCode = "P01")),
            ),
        )
        assertTrue("\"status\":\"RUNNING\"" in sseSample && "\"contextTokens\":0" in sseSample && "\"projectId\":\"p1\"" in sseSample, "dataJson must always encode round status=RUNNING, projectId and contextTokens=0: $sseSample")
        val resumableRunJson = contentNegotiationJson.encodeToString(
            dev.voirilyn.voirilean.dataClass.AgentRunSummary(
                id = "run-r", userId = UserId(1),
                currentSessionId = SessionId("sess-r"), resumable = true,
                status = dev.voirilyn.voirilean.dataClass.AgentRunStatus.STOPPED,
                createdAt = Instant.fromEpochSeconds(1700000000L),
            ),
        )
        assertTrue(""""resumable":true""" in resumableRunJson, "AgentRunSummary must encode resumable flag: $resumableRunJson")
        assertTrue(dev.voirilyn.voirilean.dataClass.AgentRunStatus.WAITING.isActive(), "WAITING must be treated as an active status")

        // 7. Embedded agent-sidecar bundle & agent-sandbox Dockerfile inside voirilean.jar + budget validation
        val agentDefaults = dev.voirilyn.voirilean.config.AgentCentralConfig()
        assertTrue(agentDefaults.maxDurationMinutes == 1440, "AgentCentralConfig.maxDurationMinutes must default to 1440")
        val resolveTargeting = dev.voirilyn.voirilean.agent.AgentRunService.Companion::resolveRunTargeting
        assertTrue(resolveTargeting(ProjectId("p1"), "P01", false, null, false) == (1 to false), "targeted card defaults to maxCards=1 and waitWhenIdle=false")
        assertTrue(resolveTargeting(ProjectId("p1"), "P01", false, 1, false) == (1 to false), "targeted card accepts maxCards=1")
        assertTrue(resolveTargeting(ProjectId("p1"), null, true, null, false) == (1 to false), "resumeSessionId defaults to maxCards=1 and waitWhenIdle=false")
        assertTrue(resolveTargeting(null, null, false, null, true) == (10 to true), "untargeted global run defaults to maxCards=10 and preserves waitWhenIdle")
        assertTrue(resolveTargeting(ProjectId("p1"), null, false, 1, false) == (1 to false), "untargeted scoped run accepts maxCards=1")
        assertTrue(
            runCatching { resolveTargeting(null, "P01", false, 1, false) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(ProjectId("p1"), "P01", false, 2, false) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(ProjectId("p1"), "P01", false, 0, false) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(ProjectId("p1"), "P01", false, 1, true) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(ProjectId("p1"), null, true, 5, false) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(ProjectId("p1"), null, true, 1, true) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(null, null, false, 0, false) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveTargeting(null, null, false, 101, false) }.exceptionOrNull() is IllegalArgumentException,
            "targeted runs must reject missing project, maxCards!=1, and waitWhenIdle=true; untargeted runs must reject maxCards outside 1..100",
        )
        val resolveBudgets = dev.voirilyn.voirilean.agent.AgentRunService.Companion::resolveRunBudgets
        assertTrue(resolveBudgets(null, null, null, 1440) == Triple(0, 0L, 360), "null budgets default to unlimited steps/tokens and 360m")
        assertTrue(resolveBudgets(null, null, null, 120) == Triple(0, 0L, 120), "null duration defaults to min(360, maxDurationMinutes)")
        assertTrue(resolveBudgets(5, 1_000_000_000L, 2000, 2880) == Triple(5, 1_000_000_000L, 2000), "positive steps/tokens are unclamped and duration within cap succeeds")
        assertTrue(resolveBudgets(50_000, 0L, 1, 1440) == Triple(50_000, 0L, 1), "large steps and 1m duration accepted without clamping")
        assertTrue(
            runCatching { resolveBudgets(-1, 0L, 60, 1440) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveBudgets(0, -1L, 60, 1440) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveBudgets(0, 0L, 0, 1440) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveBudgets(0, 0L, -5, 1440) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { resolveBudgets(0, 0L, 1441, 1440) }.exceptionOrNull() is IllegalArgumentException,
            "negative steps/tokens, non-positive duration, and duration above maxDurationMinutes must fail",
        )
        val fatJarPath = System.getProperty("voirilean.fatJar")
        assertTrue(!fatJarPath.isNullOrBlank() && File(fatJarPath).isFile, "voirilean.fatJar must exist for embedded asset verification")
        java.util.zip.ZipFile(File(fatJarPath!!)).use { zf ->
            val sidecarEntry = zf.getEntry("agent-sidecar/server.js")
            assertTrue(sidecarEntry != null && sidecarEntry.size > 100_000L, "voirilean.jar must bundle agent-sidecar/server.js (>100KB)")
            val dockerfileEntry = zf.getEntry("agent-sandbox/Dockerfile")
            assertTrue(dockerfileEntry != null, "voirilean.jar must bundle agent-sandbox/Dockerfile")
            val dockerfileText = zf.getInputStream(dockerfileEntry!!).readAllBytes().toString(Charsets.UTF_8)
            assertTrue("FROM debian:bookworm-slim" in dockerfileText, "embedded Dockerfile must be valid")
        }
    } finally {
        FileUtils.deleteRecursivelySafe(tmp)
    }
    println("[PASS] Built-in Agent crypto, SSRF guard, ephemeral agt_ workspace ZIP, 6-frame protocol, anti-leak Docker flags & JAR-embedded assets")
}

private fun testEmailServiceAndVerificationCodeFlow() {
    val svc = dev.voirilyn.voirilean.mail.EmailService
    assertTrue(svc.normalizeEmail("  Alice.Test+1@Example.COM ") == "alice.test+1@example.com", "normalizeEmail trims & lowercases")
    assertTrue(svc.normalizeEmail("admin@voirilean.local") == "admin@voirilean.local", "local TLD accepted")
    assertTrue(svc.normalizeEmail("not-an-email") == null && svc.normalizeEmail("alice@localhost") == null && svc.normalizeEmail("a@b.com\r\nBcc:x@y.com") == null, "invalid/CRLF emails rejected")

    val key = dev.voirilyn.voirilean.JwtAuth.deriveHmacKey("email-verification-code")
    val hReg = svc.computeCodeHash(key, "alice@example.com", dev.voirilyn.voirilean.dataClass.EmailCodePurpose.REGISTER, "123456")
    val hReset = svc.computeCodeHash(key, "alice@example.com", dev.voirilyn.voirilean.dataClass.EmailCodePurpose.RESET_PASSWORD, "123456")
    val hOther = svc.computeCodeHash(key, "bob@example.com", dev.voirilyn.voirilean.dataClass.EmailCodePurpose.REGISTER, "123456")
    assertTrue(hReg.length == 64 && hReg != hReset && hReg != hOther, "HMAC code hash must be 64-hex and isolated by purpose & email")

    assertTrue(!dev.voirilyn.voirilean.config.MailConfig().isConfigured() && ConfigLoader.CURRENT_CONFIG_VERSION == 14, "blank MailConfig unconfigured & configVersion=14")
    val yamlText = ConfigLoader.configSerializer.encodeToString(
        dev.voirilyn.voirilean.config.CentralYamlConfig.serializer(),
        dev.voirilyn.voirilean.config.CentralYamlConfig(configVersion = ConfigLoader.CURRENT_CONFIG_VERSION),
    )
    assertTrue("\nmail:\n" in yamlText && "fromAddress:" in yamlText && !yamlText.substringAfter("\nmail:\n").substringBefore("\nsessions:").contains("enabled:"), "central.yaml mail block must exist without mail.enabled")

    val receivedRcpt = mutableListOf<String>()
    val receivedData = StringBuilder()
    val server = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
    val thread = Thread {
        runCatching {
            server.soTimeout = 10_000
            server.accept().use { sock ->
                sock.soTimeout = 10_000
                val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                val writer = sock.getOutputStream().bufferedWriter(Charsets.UTF_8)
                fun reply(s: String) { writer.write("$s\r\n"); writer.flush() }
                reply("220 localhost MockSMTP")
                var inData = false
                while (true) {
                    val line = reader.readLine() ?: break
                    if (inData) { if (line == ".") { inData = false; reply("250 OK") } else receivedData.append(line).append('\n'); continue }
                    val up = line.uppercase()
                    when {
                        up.startsWith("EHLO") || up.startsWith("HELO") -> reply("250-localhost\r\n250 SIZE 10485760")
                        up.startsWith("RCPT TO:") -> { receivedRcpt += line; reply("250 OK") }
                        up == "DATA" -> { inData = true; reply("354 End data with <CR><LF>.<CR><LF>") }
                        up == "QUIT" -> { reply("221 Bye"); break }
                        else -> reply("250 OK")
                    }
                }
            }
        }
    }.apply { isDaemon = true; start() }

    try {
        val cfg = dev.voirilyn.voirilean.config.MailConfig(host = "127.0.0.1", port = server.localPort, security = dev.voirilyn.voirilean.config.MailSecurity.NONE, fromAddress = "noreply@voirilean.test")
        assertTrue(cfg.isConfigured(), "populated MailConfig must be configured")
        kotlinx.coroutines.runBlocking { svc.sendViaSmtp(cfg, svc.buildCodeEmail("alice@example.com", dev.voirilyn.voirilean.dataClass.EmailCodePurpose.REGISTER, "482913")) }
        thread.join(5000)
        assertTrue(receivedRcpt.any { "alice@example.com" in it.lowercase() } && receivedData.isNotBlank(), "SMTP server must receive message for alice@example.com")
    } finally { runCatching { server.close() } }

    val fatJarPath = System.getProperty("voirilean.fatJar")
    assertTrue(!fatJarPath.isNullOrBlank() && File(fatJarPath).isFile, "voirilean.fatJar must exist")
    java.util.zip.ZipFile(File(fatJarPath!!)).use { zf ->
        assertTrue(zf.getEntry("org/eclipse/angus/mail/smtp/SMTPTransport.class") != null, "voirilean.jar must bundle Angus SMTPTransport")
        assertTrue(zf.getEntry("META-INF/services/jakarta.mail.Provider") != null || zf.getEntry("META-INF/javamail.default.providers") != null, "voirilean.jar must preserve Jakarta Mail providers")
    }
    println("[PASS] EmailService normalization, HMAC isolation, local SMTP delivery & Fat JAR Jakarta Mail providers")
}

private fun testAdminSystemSettingsHotReloadAndRedaction() {
    val tmp = Files.createTempDirectory("voirilean-settings-test-").toFile()
    try {
        val yamlFile = File(tmp, "central.yaml")
        val initial = dev.voirilyn.voirilean.config.CentralYamlConfig(
            configVersion = ConfigLoader.CURRENT_CONFIG_VERSION, serverHost = listOf("api.example.com"),
            jwt = dev.voirilyn.voirilean.config.JwtConfig("super-secret-jwt"),
            database = dev.voirilyn.voirilean.config.DatabaseRootConfig(dev.voirilyn.voirilean.config.SqlDbConfig(password = "pg-secret-pw")),
            system = dev.voirilyn.voirilean.config.SystemConfig(frontendDir = "/srv/frontend", workspaceTemplateDir = "/srv/tpl", publicBaseUrl = "https://old.example.com", workerBundle = dev.voirilyn.voirilean.config.WorkerBundleConfig(workerJarPath = "/srv/app.jar")),
            mail = dev.voirilyn.voirilean.config.MailConfig(host = "smtp.old.com", port = 465, username = "u@old.com", password = "mail-secret-pw", fromAddress = "u@old.com"),
            agent = dev.voirilyn.voirilean.config.AgentCentralConfig(
                enabled = true, encryptionKey = "enc-key-secret", sidecarUrl = "http://127.0.0.1:18765",
                webSearch = dev.voirilyn.voirilean.config.WebSearchConfig("TAVILY", "tvly-secret", ""),
                mcpServers = listOf(dev.voirilyn.voirilean.config.McpServerConfig("tavily", true, "https://mcp.tavily.com/mcp/?foo=1", mapOf("Authorization" to "Bearer mcp-secret-tok", "X-Keep" to "v1"), listOf("tavily-search"), 30)),
            ),
        )
        FileUtils.atomicWriteText(yamlFile, ConfigLoader.configSerializer.encodeToString(dev.voirilyn.voirilean.config.CentralYamlConfig.serializer(), initial))
        ConfigLoader.initCentral(yamlFile)

        val view = ConfigLoader.central.toAdminSettingsView()
        assertTrue(view.mail.password == "" && view.hasMailPassword && view.agent.encryptionKey == "" && view.hasAgentEncryptionKey && view.agent.webSearch.apiKey == "" && view.hasWebSearchApiKey, "secrets redacted with has* flags")
        assertTrue(view.agent.mcpServers.size == 1 && view.agent.mcpServers[0].headers == mapOf("Authorization" to "", "X-Keep" to ""), "MCP header keys kept and secret values redacted")
        assertTrue(view.system.frontendDir == "" && view.system.workspaceTemplateDir == "" && view.system.workerBundle.workerJarPath == null, "host paths scrubbed")
        val httpJson = dev.voirilyn.voirilean.plugin.contentNegotiation.contentNegotiationJson
        val jsonText = httpJson.encodeToString(dev.voirilyn.voirilean.config.AdminSettingsView.serializer(), view)
        assertTrue(listOf("mail-secret-pw", "enc-key-secret", "tvly-secret", "mcp-secret-tok", "pg-secret-pw", "super-secret-jwt").none { it in jsonText }, "JSON leaks zero secrets")
        val rt = httpJson.decodeFromString(dev.voirilyn.voirilean.config.AdminSettingsView.serializer(), jsonText.replace("\"PT168H\"", "\"P14D\""))
        assertTrue(rt.logger.logFileSaveTime.inWholeDays == 14L, "LoggerConfig P14D duration round-trip")

        val updated = ConfigLoader.updateCentral {
            it.applyAdminSettings(rt.copy(
                auth = rt.auth.copy(allowSelfRegister = false, tokenValidityDays = 14),
                mail = rt.mail.copy(host = "smtp.new.com", password = ""),
                system = rt.system.copy(publicBaseUrl = "https://new.example.com/", workspaceVersion = 9, frontendDir = "/etc/passwd"),
                agent = rt.agent.copy(
                    encryptionKey = "evil", maxDurationMinutes = 720,
                    webSearch = dev.voirilyn.voirilean.config.WebSearchConfig("DEEPSEEK", "", ""),
                    mcpServers = listOf(rt.agent.mcpServers[0].copy(headers = mapOf("Authorization" to "", "X-New" to "v2"))),
                ),
                clearWebSearchApiKey = true,
            ))
        }
        assertTrue(!updated.auth.allowSelfRegister && updated.auth.tokenValidityDays == 14L && updated.mail.host == "smtp.new.com" && updated.mail.password == "mail-secret-pw" && updated.agent.webSearch.provider == "DEEPSEEK" && updated.agent.webSearch.apiKey == "" && updated.agent.maxDurationMinutes == 720, "whitelisted fields & secret merge")
        assertTrue(updated.agent.mcpServers.single().url == "https://mcp.tavily.com/mcp/?foo=1" && updated.agent.mcpServers.single().headers == mapOf("Authorization" to "Bearer mcp-secret-tok", "X-New" to "v2"), "MCP header preserve/override/delete & exact URL preservation")
        assertTrue(updated.system.publicBaseUrl == "https://new.example.com" && updated.system.workspaceVersion == 9 && updated.system.frontendDir == "/srv/frontend" && updated.system.workerBundle.workerJarPath == "/srv/app.jar", "host paths preserved")
        assertTrue(updated.jwt.secret == "super-secret-jwt" && updated.database.sql.password == "pg-secret-pw" && updated.agent.encryptionKey == "enc-key-secret" && updated.agent.sidecarUrl == "http://127.0.0.1:18765" && "smtp.new.com" in yamlFile.readText(), "unexposed secrets preserved & persisted")

        val cleared = ConfigLoader.updateCentral { it.applyAdminSettings(updated.toAdminSettingsView().copy(clearMailPassword = true)) }
        assertTrue(cleared.mail.password == "", "clearMailPassword clears secret")
        assertTrue(
            runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(system = cleared.system.copy(publicBaseUrl = "ftp://bad"))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(files = cleared.files.copy(scratchPrefix = "../escape"))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(agent = cleared.agent.copy(webSearch = dev.voirilyn.voirilean.config.WebSearchConfig("GOOGLE", "", "")))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(agent = cleared.agent.copy(mcpServers = listOf(dev.voirilyn.voirilean.config.McpServerConfig("bad name", true, "https://ok.com"))))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(agent = cleared.agent.copy(mcpServers = listOf(dev.voirilyn.voirilean.config.McpServerConfig("dup", true, "https://a.com"), dev.voirilyn.voirilean.config.McpServerConfig("dup", true, "https://b.com"))))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(agent = cleared.agent.copy(proxyUrl = "socks5://127.0.0.1:1080"))) }.exceptionOrNull() is IllegalArgumentException &&
                runCatching { cleared.applyAdminSettings(cleared.toAdminSettingsView().copy(agent = cleared.agent.copy(maxDurationMinutes = 0))) }.exceptionOrNull() is IllegalArgumentException,
            "invalid settings rejected",
        )
        val proxyEnv = dev.voirilyn.voirilean.agent.AgentSidecarClient.buildProxyEnv("http://127.0.0.1:8888", listOf(".deepseek.com", "127.0.0.1"))
        assertTrue(
            proxyEnv["HTTPS_PROXY"] == "http://127.0.0.1:8888" && proxyEnv["NO_PROXY"] == "127.0.0.1,localhost,::1,.deepseek.com" &&
                dev.voirilyn.voirilean.agent.AgentSidecarClient.buildProxyEnv("  ", listOf(".deepseek.com")).isEmpty(),
            "sidecar proxy env must enforce loopback bypass and skip when blank: $proxyEnv",
        )
    } finally { FileUtils.deleteRecursivelySafe(tmp) }
    println("[PASS] Admin system settings hot reload, redaction & validation")
}

private fun testAgentWhoAmIAndOptimizedCliOutputs() {
    val mcpWhoamiJson = dev.voirilyn.voirilean.mcp.mcpJson.encodeToString(
        AgentWhoAmIResponse("alice", "Alice", Permission.USER, false, 2, null, listOf(AgentProjectBrief(ProjectId("demo"), "Demo", "Demo Project", ProjectStatus.ACTIVE, 3, 10))),
    )
    assertTrue(""""activeSessionsCount":2""" in mcpWhoamiJson && """"moduleRoot":"Demo"""" in mcpWhoamiJson && "activeSessions\"" !in mcpWhoamiJson && "codeStats" !in mcpWhoamiJson, "MCP whoami mismatch: $mcpWhoamiJson")

    val tmp = Files.createTempDirectory("vl-unit-cli-opt")
    val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    try {
        val lastMeQuery = AtomicReference("")
        val longLogText = (1..90).joinToString("\n") { if (it == 85) "src/Demo/Impl/A.lean:12:4: error: type mismatch" else "info: compiling step $it / 90" } + "\n"
        fun reply(ex: com.sun.net.httpserver.HttpExchange, dataJsonStr: String) {
            val b = """{"code":200,"subStatus":0,"message":"OK","data":$dataJsonStr}""".toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        httpServer.createContext("/work/me") { ex ->
            val q = ex.requestURI.rawQuery ?: ""
            lastMeQuery.set(q)
            val sess = if ("includeSessions=true" in q) listOf(AgentActiveSessionBrief(SessionId("sess-other"), ProjectId("demo"), CardId.of(ProjectId("demo"), "C02"), "C02", SessionState.ACTIVE, Instant.fromEpochSeconds(1800000000L))) else null
            reply(ex, contentNegotiationJson.encodeToString(AgentWhoAmIResponse("alice", "Alice", Permission.USER, false, 1, sess, listOf(AgentProjectBrief(ProjectId("demo"), "Demo", "Demo Project", ProjectStatus.ACTIVE, 1, 4)))))
        }
        httpServer.createContext("/work/project/demo/docs") { reply(it, """[{"path":"docs/shared","name":"shared","type":"DIRECTORY","size":0,"owned":true},{"path":"OVERVIEW.md","name":"OVERVIEW.md","type":"FILE","size":18,"owned":false}]""") }
        httpServer.createContext("/work/project/demo/doc") { reply(it, """{"projectId":"demo","path":"OVERVIEW.md","content":"line one \"quoted\"\nline two","startLine":1,"endLine":2,"totalLines":2,"truncated":false,"size":27,"sha256":"abc123","owned":false}""") }
        httpServer.createContext("/work/session") { ex ->
            val p = ex.requestURI.path
            reply(ex, when {
                p == "/work/session" -> """{"sessionId":"sess-cli-1","projectId":"demo","cardId":"demo:C01","cardCode":"C01","targetPath":"src/Targets/C01.lean"}"""
                p.endsWith("/list_files") -> """{"path":"src","truncated":false,"entries":[{"path":"src/Demo/Impl/A.lean","name":"A.lean","type":"FILE","size":42,"owned":true}]}"""
                p.endsWith("/job/job-long-1/log") -> """{"jobId":"job-long-1","state":"FAILED","phase":"COMPILING","offset":0,"nextOffset":${longLogText.toByteArray().size},"eof":true,"content":${contentNegotiationJson.encodeToString(longLogText)}}"""
                else -> "{}"
            })
        }
        httpServer.start()

        val wsDir = tmp.resolve("ws")
        val zipBytes = WorkspaceZipBuilder().buildZipForCredentials("alice", "55555555-6666-7777-8888-999999999999", "http://127.0.0.1:${httpServer.address.port}", tmp.resolve("tpl").toFile(), 1)
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            generateSequence { zis.nextEntry }.forEach { ze ->
                wsDir.resolve(ze.name).also { Files.createDirectories(it.parent); Files.write(it, zis.readAllBytes()) }
            }
        }
        listOf("scripts/vl.sh", "scripts/voirilean.py").forEach { wsDir.resolve(it).toFile().setExecutable(true, false) }

        fun runCli(vararg cliArgs: String): Triple<Int, String, String> {
            val proc = ProcessBuilder("bash", "scripts/vl.sh", *cliArgs).directory(wsDir.toFile()).apply {
                environment()["NO_PROXY"] = "127.0.0.1,localhost"; environment()["no_proxy"] = "127.0.0.1,localhost"
            }.start()
            val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
            val err = proc.errorStream.readAllBytes().toString(StandardCharsets.UTF_8)
            assertTrue(proc.waitFor(30, TimeUnit.SECONDS), "vl.sh timed out")
            return Triple(proc.exitValue(), out, err)
        }

        val (rc1, out1, _) = runCli("doctor")
        assertTrue(rc1 == 0 && lastMeQuery.get().isEmpty() && "\"activeSessions\"" !in out1 && "\"localSession\"" !in out1 && "\"activeSessionsCount\":1" in out1, "doctor default: $out1")
        val (rc2, out2, _) = runCli("doctor", "--all", "--sessions")
        assertTrue(rc2 == 0 && "allProjects=true" in lastMeQuery.get() && "includeSessions=true" in lastMeQuery.get() && "sess-other" in out2, "doctor flags: $out2")

        val (rcDoc, outDoc, _) = runCli("doc", "--project", "demo", "OVERVIEW.md")
        assertTrue(rcDoc == 0 && outDoc.startsWith("# OVERVIEW.md (lines 1-2/2, 27B, sha256=abc123)") && "1: line one \"quoted\"" in outDoc, "doc text: $outDoc")
        val (rcDocJ, outDocJ, _) = runCli("doc", "--project", "demo", "OVERVIEW.md", "--json")
        val docObj = dataJson.parseToJsonElement(outDocJ) as kotlinx.serialization.json.JsonObject
        assertTrue(rcDocJ == 0 && "code" !in docObj && docObj["path"]?.toString() == "\"OVERVIEW.md\"", "doc --json: $outDocJ")

        val (rcDocs, outDocs, _) = runCli("docs", "--project", "demo", ".")
        assertTrue(rcDocs == 0 && "D docs/shared [owned]" in outDocs && "F OVERVIEW.md (18B)" in outDocs && "\"name\"" !in outDocs, "docs text: $outDocs")

        val (rcStart, outStart, errStart) = runCli("start", "--project", "demo", "C01")
        val startObj = dataJson.parseToJsonElement(outStart) as kotlinx.serialization.json.JsonObject
        assertTrue(rcStart == 0 && "code" !in startObj && "localSessionHint" !in startObj && "sessions/sess-cli-1/" in errStart, "start: $outStart / $errStart")
        assertTrue(!Files.exists(wsDir.resolve(".voirilean/session.json")), "start must not create .voirilean/session.json")
        val (rcLsNoSid, _, errLsNoSid) = runCli("ls", "src")
        assertTrue(rcLsNoSid != 0 && "--session" in errLsNoSid, "session commands without --session must fail explicitly: rc=$rcLsNoSid err=$errLsNoSid")
        val (rcLs, outLs, _) = runCli("ls", "--session", "sess-cli-1", "src")
        assertTrue(rcLs == 0 && "# src (1 entries)" in outLs && "F src/Demo/Impl/A.lean (42B) [owned]" in outLs, "ls text: $outLs")

        val (rcLog1, outLog1, errLog1) = runCli("log", "--session", "sess-cli-1", "--job", "job-long-1", "--follow")
        val archivedLog = wsDir.resolve("sessions/sess-cli-1/job-job-long-1.log")
        assertTrue(rcLog1 == 1 && Files.readString(archivedLog) == longLogText && "50 earlier lines omitted" in outLog1 && "error: type mismatch" in outLog1 && "step 1 / 90" !in outLog1 && "job-job-long-1.log" in errLog1, "tail summary: $outLog1")
        val (rcLog2, outLog2, _) = runCli("log", "--session", "sess-cli-1", "--job", "job-long-1", "--follow", "--full-log")
        assertTrue(rcLog2 == 1 && "step 1 / 90" in outLog2 && "step 90 / 90" in outLog2, "--full-log: $outLog2")
        println("[PASS] Slimmed AgentWhoAmIResponse & voirilean.py compact outputs + 40-line tail summary")
    } finally {
        httpServer.stop(0)
        FileUtils.deleteRecursivelySafe(tmp.toFile())
    }
}

private fun findLocalLakeExecutable(): File? {
    val candidates = buildList {
        val localTestTc = File("../test/toolchain")
        if (localTestTc.isDirectory) {
            localTestTc.listFiles()?.sortedBy { it.name }?.forEach { add(File(it, "bin/lake")) }
        }
        val elanTc = File(System.getProperty("user.home"), ".elan/toolchains")
        if (elanTc.isDirectory) {
            elanTc.listFiles()?.sortedBy { it.name }?.forEach { add(File(it, "bin/lake")) }
        }
    }
    return candidates.firstOrNull { it.isFile && it.canExecute() }
}

private fun testSplitProofReductionAuditAndDomino() {
    assertTrue(ConfigLoader.CURRENT_CONFIG_VERSION == 14, "CURRENT_CONFIG_VERSION must be 14")
    val defPol = ProjectPolicyConfig()
    assertTrue(
        defPol.maxChildrenPerSplit == 32 && defPol.maxSplitDepth == 128 &&
            defPol.invalidStatementThreshold == 3 && defPol.tooHardThreshold == 5 &&
            !defPol.deduplicateInvalidBySameUser && defPol.requireTerminalApproval &&
            defPol.autoRollbackGenesis && defPol.requireCardNotes,
        "ProjectPolicyConfig defaults mismatch: $defPol",
    )
    val now = Clock.System.now()
    val pid = ProjectId("demo")
    val modRoot = "Demo"
    val projStrict = sampleProject("demo", config = ProjectPolicyConfig(requireCardNotes = true))
    val projNoNotes = sampleProject("demo", config = ProjectPolicyConfig(requireCardNotes = false))

    fun mkCard(code: String, kind: CardKind, status: CardStatus = CardStatus.READY, deps: List<String> = emptyList(), owned: List<String>, target: String? = "theorem t : True := trivial") =
        CardRecord(CardId.of(pid, code), pid, code, code, kind, status, 0, "", deps, owned, target, 0, null, null, null, now, hasTargetCode = target != null)

    val parent = mkCard("P", CardKind.PROOF, owned = listOf("src/$modRoot/Impl/P.lean", "notes/P.tex"))
    val childSpec = SplitChildSpec("C1", "Child 1", CardKind.PROOF, 0, "", emptyList(), listOf("src/$modRoot/Impl/C1.lean", "notes/C1.tex"), "theorem verify_C1 : True := trivial")
    val specChild = SplitChildSpec("S1", "Spec 1", CardKind.SPEC, 0, "", emptyList(), listOf("src/$modRoot/Specs/S1.lean", "notes/S1.tex"), "theorem verify_S1 : True := trivial")

    assertTrue(CardGraphValidator.requiresSplitProof(parent, listOf(childSpec)), "PROOF->PROOF split must require split proof")
    assertTrue(!CardGraphValidator.requiresSplitProof(parent.copy(kind = CardKind.GENESIS, targetCode = null), listOf(childSpec)), "GENESIS must be exempt")
    assertTrue(!CardGraphValidator.requiresSplitProof(parent.copy(kind = CardKind.SPEC), listOf(childSpec)), "SPEC parent must be exempt")
    assertTrue(!CardGraphValidator.requiresSplitProof(parent.copy(kind = CardKind.MILESTONE), listOf(specChild)), "split with SPEC child must be exempt")

    // Default Option A enforces flat 1-level direct children for PROOF splits (no inter-child deps; existing historical deps allowed),
    // while exempt SPEC/MILESTONE planning splits still allow multi-level DAGs.
    val histDep = mkCard("HIST_D", CardKind.PROOF, CardStatus.COMPLETED, owned = listOf("src/$modRoot/Impl/Hist.lean"))
    val child2OnChild1 = SplitChildSpec("C2", "Child 2", CardKind.PROOF, 0, "", listOf("C1"), listOf("src/$modRoot/Impl/C2.lean", "notes/C2.tex"), "theorem verify_C2 : True := trivial")
    val child1OnHist = childSpec.copy(dependsOn = listOf("HIST_D"))
    val child2Flat = child2OnChild1.copy(dependsOn = listOf("HIST_D"))
    assertThrows<IllegalArgumentException>("PROOF split must reject inter-child DAG dep") {
        CardGraphValidator.validateSplit(projStrict, parent, listOf(parent, histDep), emptySet(), SplitCardRequest(listOf(childSpec, child2OnChild1), listOf("C2")))
    }
    assertThrows<IllegalArgumentException>("PROOF split must require all new children in rewireParentDependsOn") {
        CardGraphValidator.validateSplit(projStrict, parent, listOf(parent, histDep), emptySet(), SplitCardRequest(listOf(child1OnHist, child2Flat), listOf("C1")))
    }
    val flatOk = CardGraphValidator.validateSplit(projStrict, parent, listOf(parent, histDep), emptySet(), SplitCardRequest(listOf(child1OnHist, child2Flat), listOf("C1", "C2")))
    assertTrue(flatOk.children.size == 2 && "C1" in flatOk.rewireParentDependsOn && "C2" in flatOk.rewireParentDependsOn, "flat split must allow children referencing existing historical card")

    // Spec ownership-stealing guard: PROOF split may add fresh Specs/*, but must not collide with an existing SPEC card's ownedPaths
    val existingSpecCard = mkCard("SPEC_EXIST", CardKind.SPEC, status = CardStatus.READY, owned = listOf("src/$modRoot/Specs/Reserved.lean", "notes/SPEC_EXIST.tex"))
    assertThrows<IllegalArgumentException>("split specFiles colliding with existing SPEC card ownedPaths must fail") {
        CardGraphValidator.validateSplit(
            projStrict, parent, listOf(parent, histDep, existingSpecCard), emptySet(),
            SplitCardRequest(listOf(child1OnHist), listOf("C1"), specFiles = mapOf("src/$modRoot/Specs/Reserved.lean" to "def x : Nat := 1\n")),
        )
    }
    val freshSpecOk = CardGraphValidator.validateSplit(
        projStrict, parent, listOf(parent, histDep, existingSpecCard), emptySet(),
        SplitCardRequest(listOf(child1OnHist), listOf("C1"), specFiles = mapOf("src/$modRoot/Specs/FreshAux.lean" to "def y : Nat := 2\n")),
    )
    assertTrue("src/$modRoot/Specs/FreshAux.lean" in freshSpecOk.normalizedSpecFiles, "non-overlapping PROOF split specFiles must succeed")

    // Project-level write-preferring RW lock classification & deferral matrix
    val splitNoSpecsPayload = dataJson.encodeToString(PendingSplitPayload(listOf(child1OnHist), listOf("C1")))
    val splitWithSpecsPayload = dataJson.encodeToString(PendingSplitPayload(listOf(child1OnHist), listOf("C1"), specPaths = listOf("src/$modRoot/Specs/FreshAux.lean")))
    assertTrue(Jobs.projectLockMode(JobKind.ACCEPTANCE, null) == ProjectLockMode.WRITE, "ACCEPTANCE is WRITE")
    assertTrue(Jobs.projectLockMode(JobKind.TERMINAL_TYPECHECK, null) == ProjectLockMode.WRITE, "TERMINAL_TYPECHECK is WRITE")
    assertTrue(Jobs.projectLockMode(JobKind.SPLIT_TYPECHECK, splitWithSpecsPayload) == ProjectLockMode.WRITE, "SPLIT_TYPECHECK with specPaths is WRITE")
    assertTrue(Jobs.projectLockMode(JobKind.SPLIT_TYPECHECK, splitNoSpecsPayload) == ProjectLockMode.READ, "SPLIT_TYPECHECK without specPaths is READ")
    assertTrue(Jobs.projectLockMode(JobKind.REFUTATION_CHECK, null) == ProjectLockMode.READ, "REFUTATION_CHECK is READ")
    assertTrue(Jobs.projectLockMode(JobKind.REBUILD, null) == ProjectLockMode.READ, "REBUILD is READ")
    assertTrue(Jobs.projectLockMode(JobKind.LEAN, null) == ProjectLockMode.NONE && Jobs.projectLockMode(JobKind.CHECK, null) == ProjectLockMode.NONE, "LEAN/CHECK are NONE")

    assertTrue(!Jobs.isLockDeferred(ProjectLockMode.READ, false, false, false, false) && !Jobs.isLockDeferred(ProjectLockMode.WRITE, false, false, false, false), "Idle allows READ and WRITE")
    assertTrue(!Jobs.isLockDeferred(ProjectLockMode.READ, false, true, false, false) && Jobs.isLockDeferred(ProjectLockMode.WRITE, false, true, false, false), "In-flight READ shares READ, blocks WRITE")
    assertTrue(Jobs.isLockDeferred(ProjectLockMode.READ, false, false, true, false) && Jobs.isLockDeferred(ProjectLockMode.WRITE, false, false, true, false), "Earlier queued WRITE blocks later READ and later WRITE (strict FIFO)")
    assertTrue(!Jobs.isLockDeferred(ProjectLockMode.READ, false, false, false, true) && Jobs.isLockDeferred(ProjectLockMode.WRITE, false, false, false, true), "Earlier queued READ shares later READ, blocks later WRITE (no write line-jumping)")
    assertTrue(Jobs.isLockDeferred(ProjectLockMode.READ, true, false, false, false) && Jobs.isLockDeferred(ProjectLockMode.WRITE, true, false, false, false), "In-flight WRITE excludes READ and WRITE")
    assertTrue(!Jobs.isLockDeferred(ProjectLockMode.NONE, true, true, true, true), "NONE never deferred")
    val tEarly = Instant.fromEpochSeconds(1_700_000_000L)
    val tLate = Instant.fromEpochSeconds(1_700_001_000L)
    val jA = JobId("00000000-0000-0000-0000-000000000001")
    val jB = JobId("00000000-0000-0000-0000-000000000002")
    assertTrue(!Jobs.isQueuedBefore(tLate, jB, tEarly, jA), "Later queued WRITE must not block earlier queued READ")
    assertTrue(Jobs.isQueuedBefore(tEarly, jA, tLate, jB), "Earlier queued WRITE must block later queued READ")
    assertTrue(Jobs.isQueuedBefore(tEarly, jA, tEarly, jB) && !Jobs.isQueuedBefore(tEarly, jB, tEarly, jA), "Equal createdAt tie-breaks deterministically by JobId")
    val exemptSpecDag = CardGraphValidator.validateSplit(
        projStrict, parent.copy(kind = CardKind.MILESTONE), listOf(parent.copy(kind = CardKind.MILESTONE)), emptySet(),
        SplitCardRequest(listOf(specChild, childSpec.copy(dependsOn = listOf("S1"))), listOf("C1")),
    )
    assertTrue(exemptSpecDag.children.size == 2, "exempt split containing SPEC child must still allow multi-level DAG")

    // P0-B: targeted rollback cancels only triggerCard + its downstream dependents (flat siblings survive untouched)
    val rbChildren = listOf(
        mkCard("C1", CardKind.PROOF, owned = listOf("src/$modRoot/Impl/C1.lean")),
        mkCard("C2", CardKind.PROOF, deps = listOf("C1"), owned = listOf("src/$modRoot/Impl/C2.lean")),
        mkCard("C3", CardKind.PROOF, deps = listOf("C2"), owned = listOf("src/$modRoot/Impl/C3.lean")),
        mkCard("SIB", CardKind.PROOF, owned = listOf("src/$modRoot/Impl/Sib.lean")),
    )
    assertTrue(dev.voirilyn.voirilean.jobs.CardSplitService.computeAffectedCodesForRollback(rbChildren, "SIB") == setOf("SIB"), "flat sibling error must not cascade to unrelated siblings")
    assertTrue(dev.voirilyn.voirilean.jobs.CardSplitService.computeAffectedCodesForRollback(rbChildren, "C1") == setOf("C1", "C2", "C3"), "DAG error must cancel downstream dependents while preserving independent SIB")
    assertTrue(dev.voirilyn.voirilean.jobs.CardSplitService.computeAffectedCodesForRollback(rbChildren, null) == setOf("C1", "C2", "C3", "SIB"), "explicit split rollback (null trigger) cancels all children")

    val validRed = CardGraphValidator.validateReductionFiles(
        projStrict, parent, listOf(childSpec), emptySet(), emptySet(), setOf("src/$modRoot/Impl/C1.lean"),
        mapOf("src/$modRoot/Impl/P.lean" to "theorem p : True := trivial\n", "notes/P.tex" to "Reduction note."),
    )
    assertTrue(validRed.size == 2, "valid reductionFiles with note must pass")
    assertThrows<IllegalArgumentException>("reductionFiles with sorry must fail") {
        CardGraphValidator.validateReductionFiles(
            projStrict, parent, listOf(childSpec), emptySet(), emptySet(), setOf("src/$modRoot/Impl/C1.lean"),
            mapOf("src/$modRoot/Impl/P.lean" to "theorem p : True := sorry\n", "notes/P.tex" to "Note"),
        )
    }
    assertThrows<IllegalArgumentException>("reductionFiles missing required note must fail") {
        CardGraphValidator.validateReductionFiles(
            projStrict, parent, listOf(childSpec), emptySet(), emptySet(), setOf("src/$modRoot/Impl/C1.lean"),
            mapOf("src/$modRoot/Impl/P.lean" to "theorem p : True := trivial\n"),
        )
    }
    assertThrows<IllegalArgumentException>("reductionFiles overlapping child ownedPaths must fail") {
        CardGraphValidator.validateReductionFiles(
            projNoNotes, parent.copy(ownedPaths = listOf("src/$modRoot/Impl/", "notes/P.tex")),
            listOf(childSpec), emptySet(), emptySet(), emptySet(),
            mapOf("src/$modRoot/Impl/C1.lean" to "theorem p : True := trivial\n"),
        )
    }

    val sessionPayload = PendingSessionJobPayload(
        review = "Auto-domino acceptance",
        stagedStubs = mapOf("src/$modRoot/Impl/Stub.lean" to FileEntry("a".repeat(64), 42L)),
        dominoSplitId = SplitId("11111111-2222-3333-4444-555555555555"),
    )
    val decodedSessionPayload = dataJson.decodeFromString<PendingSessionJobPayload>(dataJson.encodeToString(sessionPayload))
    assertTrue(decodedSessionPayload == sessionPayload, "PendingSessionJobPayload round-trip")
    val splitPayloadWithOverlay = PendingSplitPayload(
        children = listOf(childSpec),
        rewireParentDependsOn = listOf("C1"),
        specPaths = listOf("src/$modRoot/Specs/S.lean"),
        stubPaths = listOf("src/$modRoot/Impl/C1.lean"),
        reductionPaths = listOf("src/$modRoot/Impl/P.lean"),
        overlayFiles = mapOf("src/$modRoot/Impl/P.lean" to FileEntry("b".repeat(64), 18L)),
    )
    assertTrue(
        dataJson.decodeFromString<PendingSplitPayload>(dataJson.encodeToString(splitPayloadWithOverlay)) == splitPayloadWithOverlay,
        "PendingSplitPayload overlayFiles round-trip",
    )

    // Sessionless CardStatus.ACTIVE lock (AutoDomino): blocks self-claim, overlapping sibling Impl path, and targeting maintenance card
    val activeDominoParent = parent.copy(status = CardStatus.ACTIVE)
    val overlapSibling = parent.copy(id = CardId.of(pid, "SIB_OV"), code = "SIB_OV", status = CardStatus.READY, ownedPaths = listOf("src/$modRoot/Impl/P.lean", "notes/SIB_OV.tex"))
    val disjointSibling = parent.copy(id = CardId.of(pid, "SIB_OK"), code = "SIB_OK", status = CardStatus.READY, ownedPaths = listOf("src/$modRoot/Impl/Other.lean", "notes/SIB_OK.tex"))
    val maintForParent = parent.copy(id = CardId.of(pid, "FIX_P"), code = "FIX_P", kind = CardKind.MAINTENANCE, status = CardStatus.READY, ownedPaths = listOf("src/Targets/P.lean", "notes/FIX_P.tex"), targetCode = null, hasTargetCode = false)
    val dominoCards = listOf(activeDominoParent, overlapSibling, disjointSibling, maintForParent)
    val dominoByCode = dominoCards.associateBy { it.code }
    val dominoById = dominoCards.associateBy { it.id }
    assertTrue(!CardGraphValidator.checkClaimable(projStrict, activeDominoParent, dominoByCode, dominoById, emptyList()).claimable, "Sessionless ACTIVE card must not be claimable")
    val overlapRes = CardGraphValidator.checkClaimable(projStrict, overlapSibling, dominoByCode, dominoById, emptyList())
    assertTrue(!overlapRes.claimable && overlapRes.blockKind == CardGraphValidator.ClaimBlockKind.CONFLICT, "Sessionless ACTIVE card must block overlapping Impl sibling: $overlapRes")
    assertTrue(CardGraphValidator.checkClaimable(projStrict, disjointSibling, dominoByCode, dominoById, emptyList()).claimable, "Disjoint sibling must remain claimable during AutoDomino")
    val maintRes = CardGraphValidator.checkClaimable(projStrict, maintForParent, dominoByCode, dominoById, emptyList())
    assertTrue(!maintRes.claimable && maintRes.blockKind == CardGraphValidator.ClaimBlockKind.CONFLICT, "Sessionless ACTIVE card must block concurrent maintenance card: $maintRes")

    val lakeExe = findLocalLakeExecutable()
    if (lakeExe != null) {
        val tmp = Files.createTempDirectory("vl-split-audit-lean").toFile()
        try {
            fun runCase(
                name: String,
                c1Stub: String,
                c1Target: String,
                pReduction: String,
                pTarget: String,
                extraImpl: Map<String, String> = emptyMap(),
                stubBindings: Map<String, List<String>> = mapOf("src/Demo/Impl/C1.lean" to listOf("C1")),
                allStubPaths: List<String> = stubBindings.keys.toList(),
                existingTargets: List<Pair<String, String>> = emptyList(),
            ): Pair<Int, String> {
                val dir = File(tmp, name).apply { mkdirs() }
                File(dir, "lakefile.toml").writeText(LeanImportsGenerator.defaultLakefileToml(pid, modRoot))
                val files = linkedMapOf(
                    "src/Demo/Impl/C1.lean" to c1Stub,
                    "src/Demo/Impl/P.lean" to pReduction,
                    "src/Targets/C1.lean" to c1Target,
                    "src/Targets/P.lean" to pTarget,
                ).apply { putAll(extraImpl) }
                files["src/Demo.lean"] = LeanImportsGenerator.generateUmbrellaLean(
                    modRoot,
                    files.mapValues { FileEntry("0".repeat(64), it.value.length.toLong()) },
                )
                for ((rel, text) in files) {
                    val f = File(dir, rel)
                    f.parentFile.mkdirs()
                    f.writeText(text)
                }
                val auditFile = File(dir, LeanImportsGenerator.SPLIT_REDUCTION_AUDIT_PATH)
                auditFile.parentFile.mkdirs()
                auditFile.writeText(
                    LeanImportsGenerator.generateSplitReductionAuditLean(
                        moduleRoot = modRoot,
                        parentCardCode = "P",
                        reductionPaths = listOf("src/Demo/Impl/P.lean"),
                        stubPathToTargetCodes = stubBindings,
                        allowedAxioms = listOf("propext", "Classical.choice", "Quot.sound"),
                        allStubPaths = allStubPaths,
                        newChildTargetCodes = listOf("C1"),
                        existingTargets = existingTargets,
                    )
                )
                fun exec(vararg cmd: String): Pair<Int, String> {
                    val proc = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
                    val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
                    assertTrue(proc.waitFor(120, TimeUnit.SECONDS), "Lean command timed out: ${cmd.joinToString(" ")}")
                    return proc.exitValue() to out
                }
                val (bRc, bOut) = exec(lakeExe.absolutePath, "build", "Demo", "Targets.C1", "Targets.P")
                assertTrue(bRc == 0, "Case '$name' lake build failed ($bRc):\n$bOut")
                return exec(lakeExe.absolutePath, "env", "lean", auditFile.absolutePath)
            }

            // Case A: Valid reduction using exact child contract stub + polymorphic List.foldl helper that emits internal unsafe _spec_ compiler decls
            val (rcOk, outOk) = runCase(
                name = "valid",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.C1\ndef specHelper (xs : List Nat) : Nat := xs.foldl (· + ·) 0\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
            )
            assertTrue(rcOk == 0 && "Split reduction audit passed: 1 parent declarations." in outOk, "Valid reduction must pass ($rcOk):\n$outOk")
            val splitAuditSrc = LeanImportsGenerator.generateSplitReductionAuditLean(modRoot, "P", listOf("src/Demo/Impl/P.lean"), mapOf("src/Demo/Impl/C1.lean" to listOf("C1")), listOf("propext"))
            val refuteAuditSrc = LeanImportsGenerator.generateRefutationAuditLean(modRoot, "C1", listOf("src/Demo/Impl/C1.lean"), listOf("propext"))
            assertTrue(
                splitAuditSrc.split("if voirileanIsInternalModuloPrivate ci.name then continue").size == 3 &&
                    "if voirileanIsInternalModuloPrivate ci.name then continue" in refuteAuditSrc &&
                    "trimLeft" !in splitAuditSrc &&
                    "tacticCache?" !in splitAuditSrc &&
                    "Elab.Frontend.runCommandElabM" in splitAuditSrc &&
                    "value? (allowOpaque := true)" in splitAuditSrc &&
                    "value? (allowOpaque := true)" in refuteAuditSrc &&
                    "Elab.processHeader" in splitAuditSrc &&
                    "Elab.processHeader" in refuteAuditSrc,
                "SplitReductionAudit and RefutationAudit must skip internal unsafe symbols and use Lean 4.16~4.37+ compatible APIs",
            )

            // Case B: Weak contract P ∧ Q cheat (child target only locks P, stub claims P ∧ False)
            val (rcWeak, outWeak) = runCase(
                name = "weak_contract",
                c1Stub = "theorem c1_cheat (n : Nat) : (0 + n = n) ∧ False := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := (c1_cheat n).1\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm : False := (c1_cheat 0).2\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P : False := p_thm\n",
            )
            assertTrue(rcWeak != 0 && "does not match any bound child target contract" in outWeak, "Weak contract cheat must be rejected ($rcWeak):\n$outWeak")

            // Case C: Smuggled sorry inside reduction module itself
            val (rcSmug, outSmug) = runCase(
                name = "smuggled_sorry",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\ntheorem sneaky : False := sorry\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
            )
            assertTrue(rcSmug != 0 && "Forbidden sorry in reduction module" in outSmug, "Smuggled sorry in reduction must be rejected ($rcSmug):\n$outSmug")

            // Case D: Unowned stub sorry (not bound to any child target)
            val (rcUnowned, outUnowned) = runCase(
                name = "unowned_stub",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.Rogue\ntheorem p_thm : False := rogue_thm\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P : False := p_thm\n",
                extraImpl = mapOf("src/Demo/Impl/Rogue.lean" to "theorem rogue_thm : False := sorry\n"),
            )
            assertTrue(rcUnowned != 0 && "Forbidden sorry in non-stub module" in outUnowned, "Unowned stub sorry must be rejected ($rcUnowned):\n$outUnowned")

            // Case E: Vulnerability A (1st-order) — self-referencing Prop alias inside ephemeral stubFiles
            val (rcAlias1, outAlias1) = runCase(
                name = "vuln_a_self_alias",
                c1Stub = "def Stmt : Prop := ∀ n : Nat, 0 + n = n\ntheorem c1_lem : Stmt := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 : Stmt := c1_lem\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
            )
            assertTrue(rcAlias1 != 0 && "ephemeral stub module" in outAlias1, "Self-referencing stub alias must be rejected ($rcAlias1):\n$outAlias1")

            // Case F: Vulnerability A (1st-order) — ghost non-sorry def in ephemeral stubFiles used by reductionFiles
            val (rcGhost, outGhost) = runCase(
                name = "vuln_a_ghost_def",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.C1\nimport Demo.Impl.Ghost\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + ghost_id n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
                extraImpl = mapOf("src/Demo/Impl/Ghost.lean" to "def ghost_id (n : Nat) : Nat := n\n"),
                allStubPaths = listOf("src/Demo/Impl/C1.lean", "src/Demo/Impl/Ghost.lean"),
            )
            assertTrue(rcGhost != 0 && "Forbidden non-sorry declaration from ephemeral stub module" in outGhost, "Ghost def in stub must be rejected ($rcGhost):\n$outGhost")

            // Case G: Vulnerability A (2nd-order) — BadWrapper only in Targets/C1 type, while c1_lem uses unfolded type
            val (rcAlias2, outAlias2) = runCase(
                name = "vuln_a_second_order",
                c1Stub = "def BadWrapper : Prop := ∀ n : Nat, 0 + n = n\ntheorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 : BadWrapper := c1_lem\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
            )
            assertTrue(rcAlias2 != 0 && "type must not reference non-sorry declaration from ephemeral stub module" in outAlias2, "2nd-order BadWrapper alias must be rejected ($rcAlias2):\n$outAlias2")

            // Case H: Anti-wrapper shell — child target is Meta.isDefEq to parent target
            val (rcWrap, outWrap) = runCase(
                name = "wrapper_shell",
                c1Stub = "theorem c1_wrap (k : Nat) : 0 + (0 + k) = k := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (k : Nat) : 0 + (0 + k) = k := c1_wrap k\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := c1_wrap n\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
            )
            assertTrue(rcWrap != 0 && "duplicates existing uncompleted target Targets.P" in outWrap, "isDefEq wrapper child must be rejected ($rcWrap):\n$outWrap")

            // Case I: Unified uncompleted-target duplicate/cycle gate — child matches another uncompleted card (missing Impl + same decl name)
            val (rcDupUncomp, outDupUncomp) = runCase(
                name = "dup_uncompleted",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
                existingTargets = listOf(
                    "ANC" to "import Demo.Impl.MissingUnfinished\ntheorem verify_C1 (k : Nat) : 0 + k = k := Demo.Impl.MissingUnfinished.pf k\n",
                ),
            )
            assertTrue(rcDupUncomp != 0 && "duplicates existing uncompleted target Targets.ANC" in outDupUncomp, "isDefEq duplicate/ancestor uncompleted target must be rejected ($rcDupUncomp):\n$outDupUncomp")

            // Case J: Non-equivalent uncompleted target sharing same decl name & missing Impl must pass
            val (rcDistinct, outDistinct) = runCase(
                name = "distinct_uncompleted",
                c1Stub = "theorem c1_lem (n : Nat) : 0 + n = n := sorry\n",
                c1Target = "import Demo.Impl.C1\ntheorem verify_C1 (n : Nat) : 0 + n = n := c1_lem n\n",
                pReduction = "import Demo.Impl.C1\ntheorem p_thm (n : Nat) : 0 + (0 + n) = n := Eq.trans (c1_lem (0 + n)) (c1_lem n)\n",
                pTarget = "import Demo.Impl.P\ntheorem verify_P (n : Nat) : 0 + (0 + n) = n := p_thm n\n",
                existingTargets = listOf(
                    "OTHER" to "import Demo.Impl.MissingOther\ntheorem verify_C1 (k : Nat) : k + 0 = k := Demo.Impl.MissingOther.pf k\n",
                ),
            )
            assertTrue(rcDistinct == 0 && "Split reduction audit passed:" in outDistinct, "Distinct uncompleted target must pass ($rcDistinct):\n$outDistinct")

            // Real Lean 4 P0-A Proof-Carrying Refutation audit verification (R1-R4)
            fun runRefuteCase(name: String, stub: String, target: String, refute: String): Pair<Int, String> {
                val dir = File(tmp, "refute_$name").apply { mkdirs() }
                File(dir, "lean-toolchain").writeText("leanprover/lean4:v4.16.0\n")
                File(dir, "lakefile.toml").writeText(LeanImportsGenerator.defaultLakefileToml(pid, modRoot))
                val files = linkedMapOf(
                    "src/$modRoot/Impl/C1.lean" to stub,
                    "src/Targets/C1.lean" to target,
                    LeanImportsGenerator.REFUTATION_MODULE_PATH to refute,
                )
                val dummyEntry = FileEntry("0".repeat(64), 1L)
                files["src/$modRoot.lean"] = LeanImportsGenerator.generateUmbrellaLean(modRoot, files.mapValues { dummyEntry })
                for ((rel, text) in files) File(dir, rel).apply { parentFile.mkdirs(); writeText(text) }
                val auditFile = File(dir, "RefutationAudit.lean")
                auditFile.writeText(
                    LeanImportsGenerator.generateRefutationAuditLean(
                        modRoot, "C1", listOf("src/$modRoot/Impl/C1.lean"),
                        listOf("propext", "Classical.choice", "Quot.sound"),
                    ),
                )
                fun exec(vararg cmd: String): Pair<Int, String> {
                    val proc = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
                    val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
                    assertTrue(proc.waitFor(120, TimeUnit.SECONDS), "Lean command timed out: ${cmd.joinToString(" ")}")
                    return proc.exitValue() to out
                }
                val (bRc, bOut) = exec(lakeExe.absolutePath, "build", modRoot, "Targets.C1", "Targets.${LeanImportsGenerator.REFUTATION_MODULE_NAME}")
                assertTrue(bRc == 0, "Refute case '$name' lake build failed ($bRc):\n$bOut")
                return exec(lakeExe.absolutePath, "env", "lean", auditFile.absolutePath)
            }

            val (r1Rc, r1Out) = runRefuteCase(
                "valid",
                stub = "theorem c1_bad : ∀ n : Nat, n = 0 := sorry\n",
                target = "import Demo.Impl.C1\ntheorem verify_C1 : ∀ n : Nat, n = 0 := c1_bad\n",
                refute = "theorem refute_C1 : ¬ (∀ n : Nat, n = 0) := fun h => Nat.succ_ne_zero 0 (h 1)\n",
            )
            assertTrue(r1Rc == 0 && "Refutation audit passed:" in r1Out, "Valid refutation must pass ($r1Rc):\n$r1Out")

            val (r2Rc, r2Out) = runRefuteCase(
                "stub_sorry_cheat",
                stub = "theorem c1_bad : ∀ n : Nat, n = 0 := sorry\n",
                target = "import Demo.Impl.C1\ntheorem verify_C1 : ∀ n : Nat, n = 0 := c1_bad\n",
                refute = "import Demo.Impl.C1\ntheorem refute_C1 : ¬ (∀ n : Nat, n = 0) := fun _ => Nat.succ_ne_zero 0 (c1_bad 1)\n",
            )
            assertTrue(r2Rc != 0 && "Refutation must not depend on ephemeral stub module" in r2Out, "Stub sorry cheat must be rejected ($r2Rc):\n$r2Out")

            val (r3Rc, r3Out) = runRefuteCase(
                "target_stub_def_pollution",
                stub = "def FakeStmt : Prop := False\ntheorem c1_bad : FakeStmt := sorry\n",
                target = "import Demo.Impl.C1\ntheorem verify_C1 : FakeStmt := c1_bad\n",
                refute = "theorem refute_C1 : ¬ False := id\n",
            )
            assertTrue(r3Rc != 0 && "type must not reference non-sorry declaration from ephemeral stub module" in r3Out, "Target stub def pollution must be rejected ($r3Rc):\n$r3Out")

            val (r4Rc, r4Out) = runRefuteCase(
                "mismatch",
                stub = "theorem c1_bad : ∀ n : Nat, n = 0 := sorry\n",
                target = "import Demo.Impl.C1\ntheorem verify_C1 : ∀ n : Nat, n = 0 := c1_bad\n",
                refute = "theorem refute_other : ¬ (∀ n : Nat, n = 1) := fun h => Nat.zero_ne_one (h 0)\n",
            )
            assertTrue(r4Rc != 0 && "contains no theorem matching" in r4Out, "Mismatched refutation must be rejected ($r4Rc):\n$r4Out")

            // Real Lean 4 ephemeral src/Targets.lean + single `lake build Demo Targets` + fast NameHashSet AxiomAudit
            fun runAxiomCase(name: String, implSrc: String, targetSrc: String): Pair<Int, String> {
                val dir = File(tmp, "axiom_$name").apply { mkdirs() }
                File(dir, "lean-toolchain").writeText("leanprover/lean4:v4.16.0\n")
                File(dir, "lakefile.toml").writeText(LeanImportsGenerator.defaultLakefileToml(pid, modRoot))
                val files = linkedMapOf("src/$modRoot/Impl/A.lean" to implSrc, "src/Targets/A.lean" to targetSrc)
                val dummy = FileEntry("0".repeat(64), 1L)
                val manifest = files.mapValues { dummy }
                files["src/$modRoot.lean"] = LeanImportsGenerator.generateUmbrellaLean(modRoot, manifest)
                files[LeanImportsGenerator.TARGETS_UMBRELLA_PATH] = LeanImportsGenerator.generateTargetsUmbrellaLean(manifest.keys)!!
                for ((rel, text) in files) File(dir, rel).apply { parentFile.mkdirs(); writeText(text) }
                val auditFile = File(dir, "AxiomAudit.lean").apply { writeText(LeanImportsGenerator.generateAxiomAuditLean(modRoot, manifest, listOf("propext", "Classical.choice", "Quot.sound"))) }
                fun exec(vararg cmd: String): Pair<Int, String> {
                    val proc = ProcessBuilder(*cmd).directory(dir).redirectErrorStream(true).start()
                    val out = proc.inputStream.readAllBytes().toString(StandardCharsets.UTF_8)
                    assertTrue(proc.waitFor(120, TimeUnit.SECONDS), "Lean command timed out: ${cmd.joinToString(" ")}")
                    return proc.exitValue() to out
                }
                val (bRc, bOut) = exec(lakeExe.absolutePath, "build", modRoot, "Targets")
                assertTrue(bRc == 0, "Axiom case '$name' lake build Demo Targets failed ($bRc):\n$bOut")
                return exec(lakeExe.absolutePath, "env", "lean", auditFile.absolutePath)
            }
            val (axOkRc, axOkOut) = runAxiomCase("clean", "theorem a_ok : 1 + 1 = 2 := rfl\n", "import Demo.Impl.A\ntheorem verify_A : 1 + 1 = 2 := a_ok\n")
            assertTrue(axOkRc == 0 && "Axiom audit passed:" in axOkOut, "Clean AxiomAudit via Targets umbrella must pass ($axOkRc):\n$axOkOut")
            val (axBadRc, axBadOut) = runAxiomCase("banned", "axiom cheat : False\ntheorem a_bad : False := cheat\n", "import Demo.Impl.A\ntheorem verify_A : False := a_bad\n")
            assertTrue(axBadRc != 0 && "Unapproved axioms in" in axBadOut && "cheat" in axBadOut, "Banned axiom must be rejected by fast NameHashSet AxiomAudit ($axBadRc):\n$axBadOut")

            println("[PASS] Real Lean 4 SplitReductionAudit (A-H), RefutationAudit (R1-R4) & fast AxiomAudit kernel verification")
        } finally {
            FileUtils.deleteRecursivelySafe(tmp)
        }
    } else {
        println("[SKIP] Local Lean 4 executable not found; skipped subprocess kernel audit test")
    }
    val splitTpl = WorkspaceZipBuilder::class.java.getResourceAsStream("/agent-workspace/templates/split.example.json")!!.reader().readText()
    assertTrue("\"reductionFiles\"" in splitTpl && "\"dependsOn\": []" in splitTpl && "def Statement" !in splitTpl, "split.example.json must model flat proof-carrying split without stub alias")
    println("[PASS] Proof-Carrying Split policy, Option A flat split, reduction validation & AutoDominoPayload")
}

private fun testComputeLeaderboardAggregation() {
    val t0 = Instant.parse("2026-06-01T00:00:00Z")
    val t1 = Instant.parse("2026-06-01T00:10:00Z")
    val t2 = Instant.parse("2026-06-01T00:25:00Z")
    val t3 = Instant.parse("2026-06-01T00:40:00Z")
    fun mkUser(id: Int, name: String) = UserRecord(
        UserId(id), name, name.uppercase(), "$name@example.com", "x", Permission.USER,
        workUuid = "u-$id", mcpToken = "m-$id", disabled = false, lastPasswordChange = t0, createdAt = t0,
    )
    val (uAlice, uBob, uCara) = listOf(mkUser(1, "alice"), mkUser(2, "bob"), mkUser(3, "cara"))
    val (nCentral, nAliceDel, nBobLive, nCaraDel) = List(4) { WorkerNodeId.random() }
    val nodeOwners = mapOf(nAliceDel to uAlice.id, nBobLive to uBob.id, nCaraDel to uCara.id) // central omitted

    val leanStats = listOf(
        Jobs.OwnerLeanComputeStat(uAlice.id, jobCount = 5, totalDurationMs = 300_000L),
        Jobs.OwnerLeanComputeStat(uCara.id, jobCount = 2, totalDurationMs = 900_000L),
    )
    val runs = listOf(
        AgentRuns.AgentRunComputeRow(
            workerNodeId = nBobLive, status = AgentRunStatus.RUNNING, elapsedMs = 9_999_999L,
            rounds = listOf(
                AgentRunRoundMeta(1, "demo", "C1", workerNodeId = nAliceDel.value, status = "COMPLETED", startedAt = t0.toString(), finishedAt = t1.toString()),
                AgentRunRoundMeta(2, "demo", "C2", workerNodeId = nBobLive.value, status = "COMPLETED", startedAt = t1.toString(), finishedAt = t2.toString()),
                AgentRunRoundMeta(3, "demo", "C3", workerNodeId = nBobLive.value, status = "RUNNING", startedAt = t2.toString(), finishedAt = null),
                AgentRunRoundMeta(4, "demo", "C4", workerNodeId = nCentral.value, status = "COMPLETED", startedAt = t2.toString(), finishedAt = t3.toString()),
            ),
        ),
        AgentRuns.AgentRunComputeRow(nBobLive, AgentRunStatus.WAITING, 500_000L, emptyList()),
        AgentRuns.AgentRunComputeRow(nBobLive, AgentRunStatus.COMPLETED, 100_000L, emptyList()),
        AgentRuns.AgentRunComputeRow(nCentral, AgentRunStatus.COMPLETED, 800_000L, emptyList()),
    )

    val resp = LeaderboardService.aggregateComputeLeaderboard(
        leanStats, runs, nodeOwners, listOf(uAlice, uBob, uCara).associateBy { it.id }, t3.toString(),
    )
    assertTrue(resp.entries.size == 3, "expected 3 ranked contributors, got ${resp.entries}")
    val (e1, e2, e3) = resp.entries
    assertTrue(e1.username == "bob" && e1.rank == 1 && e1.totalDurationMs == 1_000_000L && e1.sandboxRoundCount == 2, "bob mismatch: $e1")
    assertTrue(e2.username == "alice" && e2.rank == 2 && e2.totalDurationMs == 900_000L && e2.leanJobCount == 5 && e2.sandboxRoundCount == 1, "alice mismatch: $e2")
    assertTrue(e3.username == "cara" && e3.rank == 2 && e3.totalDurationMs == 900_000L && e3.leanJobCount == 2, "cara tie rank mismatch: $e3")
    println("[PASS] ComputeLeaderboardService aggregation (deleted nodes, mid-run switch, central/idle exclusion, tie ranking)")

    // Verify AgentRunEventDto always encodes explicit positive ts and readLastEventSeqFromFile handles large image lines (>200KB)
    val tmpSeqFile = Files.createTempFile("vl-agent-seq-", ".jsonl").toFile()
    try {
        val bigPayload = "A".repeat(260_000)
        val ev1 = AgentRunEventDto(seq = 1962L, ts = 1798376980907L, type = "tool_start", toolName = "read")
        val ev2 = AgentRunEventDto(seq = 1963L, ts = 1798376981019L, type = "tool_end", toolName = "read", imageBase64 = bigPayload, imageMime = "image/png")
        val line1 = dataJson.encodeToString(ev1)
        val line2 = dataJson.encodeToString(ev2)
        assertTrue("\"ts\":1798376980907" in line1, "explicit positive ts must always be serialized")
        tmpSeqFile.writeText("$line1\n$line2\n", StandardCharsets.UTF_8)
        val recoveredSeq = dev.voirilyn.voirilean.agent.AgentRunService.readLastEventSeqFromFile(tmpSeqFile)
        assertTrue(recoveredSeq == 1963L, "readLastEventSeqFromFile must recover seq across >250KB image line, got $recoveredSeq")
    } finally { tmpSeqFile.delete() }
}

private fun testUsageStatsAggregationAndWindowAlignment() {
    // 1. Timezone-aware hour/day/week (Monday) bucket alignment for UTC+8 (+480 min)
    val wedUtc8 = Instant.parse("2026-06-10T10:30:00Z").epochSeconds // 2026-06-10 18:30 CST (Wed)
    assertTrue(UsageStatsService.floorBucketStartSec(wedUtc8, "hour", 480) == Instant.parse("2026-06-10T10:00:00Z").epochSeconds, "hour alignment")
    assertTrue(UsageStatsService.floorBucketStartSec(wedUtc8, "day", 480) == Instant.parse("2026-06-09T16:00:00Z").epochSeconds, "day alignment")
    assertTrue(UsageStatsService.floorBucketStartSec(wedUtc8, "week", 480) == Instant.parse("2026-06-07T16:00:00Z").epochSeconds, "week Monday alignment")

    val spec = UsageStatsService.resolveWindowSpec("day", "14d", null, 0, Instant.parse("2026-06-14T12:00:00Z").epochSeconds)
    assertTrue(spec.bucketCount == 14 && spec.isLatest && spec.fromSec == Instant.parse("2026-06-01T00:00:00Z").epochSeconds && spec.toSec == Instant.parse("2026-06-15T00:00:00Z").epochSeconds, "14d window spec")

    // 2. All-time platform overview (must include ARCHIVED projects)
    val pAct = sampleProject("alpha")
    val pArc = sampleProject("legacy", status = ProjectStatus.ARCHIVED)
    val codeMap = mapOf(pAct.id to ProjectCodeStats(leanFiles = 10, leanTotalLines = 500, leanCodeLines = 400, theorems = 20, definitions = 8), pArc.id to ProjectCodeStats(leanFiles = 5, leanTotalLines = 250, leanCodeLines = 200, theorems = 10, definitions = 4))
    val ov = UsageStatsService.buildPlatformOverview(
        listOf(pAct, pArc), codeMap, mapOf(CardStatus.COMPLETED to 12, CardStatus.ACTIVE to 2, CardStatus.CANCELED to 3), 4,
        AgentRuns.PlatformAgentTotals(9L, 120L, TokenUsage(1000L, 4000L, 500L, 600L)), Jobs.PlatformJobTotals(50L, 900_000L),
    )
    assertTrue(ov.code.leanCodeLines == 600 && ov.projectsArchived == 1 && ov.cardsTotal == 14 && ov.tokens.total == 6100L && ov.activeContributors == 4, "overview totals")

    // 3. Current vs previous window, domino/external cards, and Top-5 model collapse into "其他"
    val u1 = UserRecord(UserId(1), "alice", "Alice", "a@e.com", "h", Permission.USER, false, "u1", "t", false, Instant.fromEpochSeconds(0), Instant.fromEpochSeconds(0))
    val tCur = Instant.parse("2026-06-14T08:15:00Z"); val tPrev = Instant.parse("2026-05-25T08:00:00Z")
    val c1 = CardId("alpha:C01"); val c2 = CardId("alpha:C02"); val cPrev = CardId("alpha:C00")
    val cards = listOf(
        Cards.CompletedCardStatRow(c1, pAct.id, CardKind.PROOF, u1.id, "m1", tCur),
        Cards.CompletedCardStatRow(c2, pAct.id, CardKind.SPEC, u1.id, null, tCur),
        Cards.CompletedCardStatRow(cPrev, pAct.id, CardKind.PROOF, u1.id, "m1", tPrev),
    )
    val dayStart = UsageStatsService.floorBucketStartSec(tCur.epochSeconds, "day", 0)
    val jobBuckets = listOf(
        Jobs.JobBucketStatRow(dayStart, JobState.PASSED, JobKind.ACCEPTANCE, u1.id, 1, 5000L),
        Jobs.JobBucketStatRow(dayStart, JobState.PASSED, JobKind.SPLIT_TYPECHECK, u1.id, 1, 2000L),
        Jobs.JobBucketStatRow(dayStart, JobState.PASSED, JobKind.REBUILD, null, 1, 3000L),
    )
    val dominoCards = listOf(c1 to tCur)
    val hourly = (1..6).map { i ->
        AgentUsageHourly.UsageHourlyRow(Instant.parse("2026-06-14T08:00:00Z"), u1.id, "alpha", "m$i", i, TokenUsage((7 - i) * 100L, 0L, 0L, 0L))
    }
    val agg = UsageStatsService.aggregateWindow(spec, cards, hourly, jobBuckets, dominoCards, mapOf(u1.id to u1), mapOf(pAct.id to pAct), codeMap)
    assertTrue(agg.buckets.size == 14 && agg.summary.cardsCompleted == 2 && agg.summary.cardsDomino == 1 && agg.summary.cardsExternal == 1 && agg.summary.splitsApplied == 1, "current window summary")
    assertTrue(agg.prevSummary.cardsCompleted == 1 && agg.topModels == listOf("m1", "m2", "m3", "m4", "m5"), "prev summary & top5 models")
    val lastBucket = agg.buckets.last()
    assertTrue(lastBucket.tokensByModel["m1"] == 600L && lastBucket.tokensByModel["其他"] == 100L && agg.byModel.size == 6, "top5 collapse")
    val encoded = dataJson.encodeToString(UsageStatsResponse(spec.toSec, ov, UsageWindowMeta("day", "14d", spec.fromSec, spec.toSec, 0, true), agg.summary, agg.prevSummary, agg.topModels, agg.buckets, agg.byModel, agg.byUser, agg.byProject, emptyList(), agg.topModels))
    assertTrue("\"其他\":100" in encoded && "\"cardsDomino\":1" in encoded, "json round-trip")

    // 4. All-time tableScope breakdown (including multi-project run rounds attribution)
    val allRuns = listOf(
        AgentRuns.AllTimeRunUsageRow(u1.id, pAct.id, "m1", 20, TokenUsage(1000L, 4000L, 0L, 500L), emptyList()),
        AgentRuns.AllTimeRunUsageRow(u1.id, null, "m2", 10, TokenUsage(200L, 800L, 0L, 0L), listOf(
            AgentRunRoundMeta(round = 1, projectId = "alpha", cardCode = "C01", status = "COMPLETED", stepCount = 6, totalTokens = 600L),
            AgentRunRoundMeta(round = 2, projectId = "legacy", cardCode = "C02", status = "COMPLETED", stepCount = 4, totalTokens = 400L),
        )),
    )
    val (allM, allU, allP) = UsageStatsService.aggregateAllTimeBreakdowns(
        listOf(Cards.CompletedBreakdownRow(pAct.id, u1.id, "m1", 5), Cards.CompletedBreakdownRow(pArc.id, u1.id, null, 3)),
        allRuns, mapOf(u1.id.value to 12), null, mapOf(u1.id to u1), mapOf(pAct.id to pAct, pArc.id to pArc), codeMap,
    )
    assertTrue(allM.size == 2 && allM[0].tokens.total == 5500L && allU.single().jobsPassed == 12 && allU.single().cardsCompleted == 8, "all-time model/user totals")
    assertTrue(allP.first { it.projectId == "alpha" }.totalTokens == 6100L && allP.first { it.projectId == "legacy" }.totalTokens == 400L, "all-time project round attribution")
    println("[PASS] UsageStatsService time-bucket alignment, overview, domino/Top5 & all-time breakdown aggregation")
}

private fun testWorkerTokenAuthAndNodeConfig() {
    val t1 = dev.voirilyn.voirilean.database.WorkerNodes.generateAuthToken()
    val t2 = dev.voirilyn.voirilean.database.WorkerNodes.generateAuthToken()
    assertTrue(t1.startsWith("vlw_") && t1.length == 52 && t1 != t2, "generateAuthToken must yield unique 52-char vlw_ tokens")

    val welcome = WorkerFrame.CentralWelcome(
        nodeId = "node-1",
        requiredEnvs = emptyList(),
        config = WorkerFrame.CentralConfigUpdate(true, 4, true, true, false, false, true),
        heartbeatIntervalSeconds = 15L,
    )
    val encWelcome = wsJson.encodeToString(WorkerFrame.serializer(), welcome)
    assertTrue("authToken" !in encWelcome, "CentralWelcome must not carry transitional authToken")
    val decoded = wsJson.decodeFromString(WorkerFrame.serializer(), encWelcome) as WorkerFrame.CentralWelcome
    assertTrue(decoded.nodeId == "node-1" && decoded.heartbeatIntervalSeconds == 15L, "CentralWelcome round-trip mismatch")

    val renameReq = dataJson.decodeFromString<UpdateWorkerConfigRequest>("""{"nodeName":"gpu-renamed","configuredSlots":4}""")
    assertTrue(renameReq.nodeName == "gpu-renamed" && renameReq.configuredSlots == 4, "UpdateWorkerConfigRequest nodeName round-trip")
    println("[PASS] Worker token generation, pure CentralWelcome & UpdateWorkerConfigRequest nodeName")
}
