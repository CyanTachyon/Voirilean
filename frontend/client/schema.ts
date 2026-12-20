export interface ApiResponse<T> { code: number; subStatus: number; message: string; data: T; }
export interface Slice<T> { totalSize: number; begin: number; count: number; list: T[]; }

export interface UserDto {
  id: number;
  username: string;
  displayName: string;
  email: string | null;
  permission: "USER" | "ADMIN";
  canCreateProject: boolean;
  workUuid: string;
  adminProjectIds: string[];
}

export interface UserProfile extends UserDto { activeSessionsCount: number; workerNodesCount: number; }
export interface WorkerBundlePlatformView {
  id: string;
  label: string;
  osFamily: "linux" | "macos" | "windows" | "any" | string;
  includesJre: boolean;
  status: "READY" | "DOWNLOADING" | "PENDING" | "FAILED" | string;
  jreVersion?: string | null;
  jreSizeBytes?: number | null;
  estimatedBundleBytes?: number | null;
  error?: string | null;
}
export interface WorkerBundleStatusResponse {
  enabled: boolean;
  jarAvailable: boolean;
  jarSizeBytes?: number | null;
  serverUrl: string;
  suggestedNodeName: string;
  platforms: WorkerBundlePlatformView[];
}
export interface AdminUserView extends Omit<UserDto, "workUuid" | "email"> { disabled: boolean; }
export interface AuthSiteConfig { allowSelfRegister: boolean; inviteCodeRequired: boolean; }
export interface AuthResponse { token: string; user: UserDto; }

export interface ProjectPolicyConfig {
  maxChildrenPerSplit: number;
  maxSplitDepth: number;
  invalidStatementThreshold: number;
  deduplicateInvalidBySameUser: boolean;
  requireTerminalApproval: boolean;
  autoRollbackGenesis: boolean;
  requireCardNotes: boolean;
}

export interface ProjectDependencyBrief {
  dependsOnProjectId: string;
  dependsOnModuleRoot: string;
  pinnedLeanRevisionSeq: number;
}

export interface ProjectDependencyView {
  dependsOnProjectId: string;
  dependsOnTitle: string;
  dependsOnModuleRoot: string;
  dependsOnStatus: "ACTIVE" | "COMPLETED" | "ARCHIVED";
  pinnedLeanRevisionSeq: number;
  latestLeanRevisionSeq: number;
  updateAvailable: boolean;
  direct: boolean;
  viaProjectIds: string[];
  createdAt?: string | null;
  updatedAt?: string | null;
}

export interface ProjectDependentBrief {
  projectId: string;
  title: string;
  moduleRoot: string;
  status: "ACTIVE" | "COMPLETED" | "ARCHIVED";
  pinnedLeanRevisionSeq: number;
}

export type DependencyRequestAction = "ADD" | "UPGRADE" | "REMOVE";
export type DependencyRequestStatus = "PENDING" | "APPROVED" | "REJECTED" | "CANCELED";

export interface ProjectDependencyRequestView {
  id: string;
  projectId: string;
  dependsOnProjectId: string;
  dependsOnTitle: string;
  dependsOnModuleRoot: string;
  action: DependencyRequestAction;
  requestedLeanRevisionSeq?: number | null;
  appliedLeanRevisionSeq?: number | null;
  status: DependencyRequestStatus;
  reason: string;
  requestedByUserId?: number | null;
  requestedByUsername?: string | null;
  requestedByDisplayName?: string | null;
  sessionId?: string | null;
  cardCode?: string | null;
  reviewedByUserId?: number | null;
  reviewedByUsername?: string | null;
  reviewNote?: string | null;
  createdAt: string;
  reviewedAt?: string | null;
}

export interface ProjectDependenciesResponse {
  projectId: string;
  moduleRoot: string;
  runtimeEnvHash: string;
  headLeanRevisionSeq: number;
  dependencies: ProjectDependencyView[];
  transitiveDependencies: ProjectDependencyView[];
  dependents: ProjectDependentBrief[];
  requests: ProjectDependencyRequestView[];
}

export interface SnapshotProject {
  id: string;
  slug: string;
  moduleRoot?: string;
  title: string;
  goal: string;
  status: "ACTIVE" | "COMPLETED" | "ARCHIVED";
  leanToolchain: string;
  headRevisionSeq: number;
  dependencyCount?: number;
  pendingDependencyRequests?: number;
  dependencies?: ProjectDependencyBrief[];
}

export interface ProjectCodeStats {
  leanFiles: number;
  leanTotalLines: number;
  leanCodeLines: number;
  specLines: number;
  implLines: number;
  targetLines: number;
  declarations: number;
  theorems: number;
  definitions: number;
  noteFiles: number;
  noteLines: number;
  docFiles: number;
  docBytes: number;
}

export interface ProjectBuildCacheStatus {
  cached: boolean;
  cachedLeanRevisionSeq?: number | null;
  cachedModules: number;
  upToDate: boolean;
  activeRebuildJobId?: string | null;
  activeRebuildState?: string | null;
  activeRebuildPhase?: string | null;
  lastRebuildJobId?: string | null;
  lastRebuildState?: string | null;
  lastRebuildFinishedAt?: number | null;
  lastRebuildDurationMs?: number | null;
  lastRebuildFailureReason?: string | null;
}

export interface RebuildProjectResponse {
  jobId: string;
  projectId: string;
  moduleRoot: string;
  targetLeanRevisionSeq: number;
  clean: boolean;
  state: string;
  warning?: string | null;
  createdAt: string;
}

export interface ProjectSummary extends SnapshotProject {
  moduleRoot: string;
  runtimeEnvHash?: string;
  headLeanRevisionSeq?: number;
  config: ProjectPolicyConfig;
  completedCards: number;
  totalCards: number;
  activeSessions: number;
  readyWorkers: number;
  dependencyCount?: number;
  pendingDependencyRequests?: number;
  dependencies?: ProjectDependencyBrief[];
  codeStats: ProjectCodeStats;
  buildCache?: ProjectBuildCacheStatus;
  createdAt?: string;
}

export interface ProjectAdminMemberView {
  userId: number;
  username: string;
  displayName: string;
  grantedByUsername?: string | null;
  createdAt: string;
}

export interface ProjectGlobalAdminBrief {
  userId: number;
  username: string;
  displayName: string;
}

export interface ProjectAdminListResponse {
  projectId: string;
  admins: ProjectAdminMemberView[];
  globalAdmins: ProjectGlobalAdminBrief[];
}

export interface ProjectAdminCandidateView {
  userId: number;
  username: string;
  displayName: string;
}

export interface ProjectListResponse { projects: ProjectSummary[]; }
export interface DocsFileEntry { path: string; name: string; type: "FILE" | "DIRECTORY"; size: number; }
export interface ApprovalReviewFile { path: string; content: string; }
export interface ApprovalSpecCardBrief { code: string; status: string; ownedPaths: string[]; }

export type NodeStatus =
  | "completed" | "active" | "ready" | "blocked"
  | "pending_approval" | "needs_human_review" | "error" | "canceled";

export type CardKind = "GENESIS" | "TERMINAL" | "SPEC" | "PROOF" | "MAINTENANCE";
export type JobKind = "LEAN" | "CHECK" | "ACCEPTANCE" | "REBUILD" | "SPLIT_TYPECHECK" | "TERMINAL_TYPECHECK";

export interface LeanDeclaration {
  name: string;
  shortName: string;
  kind: string;
  signature: string;
  line: number;
  context?: string[];
}

export interface LeanModule {
  id: string;
  path: string;
  imports: string[];
  declarations: LeanDeclaration[];
  taskIds: string[];
  blobHash: string;
  declarationCount: number;
  declarationIndex: { name: string; line: number }[];
}

export interface CardFeedbackView {
  id: string;
  kind: "GIVE_UP" | "INVALID_STATEMENT" | "ROLLBACK_NOTICE" | "HUMAN_NOTE" | string;
  reason?: string | null;
  message: string;
  byUsername?: string | null;
  resolvedByRollback: boolean;
  createdAt: string;
}

export interface CardApprovalContext {
  card: {
    description: string;
    targetPath?: string | null;
    feedbacks: CardFeedbackView[];
  };
  targetFile?: ApprovalReviewFile | null;
  specFiles: ApprovalReviewFile[];
  specCards: ApprovalSpecCardBrief[];
  genesisReview?: string | null;
}

export interface PanelCardRef {
  code: string;
  title: string;
  kind: CardKind;
  status: NodeStatus;
}

export interface CardGiveUpStats {
  totalSessions: number;
  activeSessions: number;
  completedSessions: number;
  givenUpSessions: number;
  timedOutSessions: number;
  rolledBackSessions: number;
  invalidStatementTotal: number;
  invalidStatementUnresolved: number;
  invalidStatementThreshold: number;
  deduplicateInvalidBySameUser: boolean;
  tooHardCount: number;
  otherGiveUpCount: number;
}

export interface PanelCardSessionItem {
  id: string;
  state: string;
  username?: string | null;
  displayName?: string | null;
  email?: string | null;
  failureReason?: string | null;
  jobCount: number;
  lastJobKind?: string | null;
  lastJobState?: string | null;
  createdAt: string;
  expiresAt: string;
  endedAt?: string | null;
  durationMs?: number | null;
}

export interface PanelSessionJobItem {
  id: string;
  kind: JobKind;
  state: string;
  phase: string;
  targetPaths: string[];
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  slotIndex?: number | null;
  buildSeedUsed: boolean;
  publishedRevisionSeq?: number | null;
  attempt: number;
  rebaseAttempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  durationMs?: number | null;
  totalMs?: number | null;
  createdAt: string;
  startedAt?: string | null;
  finishedAt?: string | null;
}

export interface PanelSessionDetailResponse {
  id: string;
  projectId: string;
  cardCode: string;
  cardTitle: string;
  cardKind: CardKind;
  state: string;
  username?: string | null;
  displayName?: string | null;
  email?: string | null;
  failureReason?: string | null;
  createdAt: string;
  expiresAt: string;
  endedAt?: string | null;
  durationMs?: number | null;
  jobs: PanelSessionJobItem[];
}

export interface JobStepRecord {
  key: string;
  label: string;
  status: "pending" | "running" | "passed" | "failed" | "skipped" | "cancelled" | string;
  detail?: string | null;
  progressCurrent?: number | null;
  progressTotal?: number | null;
  progressUnit?: string | null;
  startedAt?: number | null;
  finishedAt?: number | null;
  durationMs?: number | null;
}

export interface JobAttemptRecord {
  attempt: number;
  rebaseAttempt: number;
  state: string;
  phase: string;
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  slotIndex?: number | null;
  buildSeedUsed: boolean;
  exitCode?: number | null;
  failureReason?: string | null;
  logStartOffset: number;
  logEndOffset?: number | null;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
  durationMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  steps: JobStepRecord[];
}

export interface PanelJobDetailResponse {
  id: string;
  projectId: string;
  projectSlug: string;
  projectTitle: string;
  cardCode: string;
  cardTitle: string;
  sessionId?: string | null;
  kind: JobKind;
  state: string;
  phase: string;
  ownerUsername?: string | null;
  ownerDisplayName?: string | null;
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  slotIndex?: number | null;
  targetPaths: string[];
  targetMainlineRevisionSeq?: number | null;
  publishedRevisionSeq?: number | null;
  buildSeedUsed: boolean;
  attempt: number;
  rebaseAttempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  durationMs?: number | null;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
  attempts: JobAttemptRecord[];
}

export interface JobLogSlice {
  jobId: string;
  state: string;
  phase?: string | null;
  offset: number;
  nextOffset: number;
  eof: boolean;
  content: string;
}

export interface PanelCardDetailResponse {
  id: string;
  projectId: string;
  code: string;
  title: string;
  kind: CardKind;
  status: NodeStatus;
  priority: number;
  splitDepth: number;
  description: string;
  ownedPaths: string[];
  notesPaths: string[];
  targetPath?: string | null;
  createdBySplitId?: string | null;
  parentCard?: PanelCardRef | null;
  siblings: PanelCardRef[];
  dependsOn: PanelCardRef[];
  dependents: PanelCardRef[];
  completedByUsername?: string | null;
  completedByDisplayName?: string | null;
  completedAt?: string | null;
  completionDurationMs?: number | null;
  reviewSummary?: string | null;
  updatedAt: string;
  giveUpStats: CardGiveUpStats;
  sessions: PanelCardSessionItem[];
  feedbacks: CardFeedbackView[];
}

export interface AdminMarkCardStatusResponse {
  id: string;
  code: string;
  status: string;
  affectedCardCodes: string[];
}

export interface WorkerNodeView {
  id: string;
  ownerUsername: string;
  nodeName: string;
  label: string;
  isBuiltinCentral: boolean;
  online: boolean;
  enabled: boolean;
  configuredSlots: number;
  hardwareMaxSlots: number;
  busySlots: number;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic: boolean;
  runtimeMatched: boolean;
  readyEnvs: string[];
  preparingEnvs: string[];
  failedEnvs: Record<string, string>;
  envVersions: Record<string, string>;
  cpuCores?: number | null;
  memoryTotalBytes?: number | null;
  diskTotalBytes?: number | null;
  canEditSlots: boolean;
  canEditRoles: boolean;
}

export interface ProgressNode {
  id: string;
  title: string;
  cardKind: CardKind;
  status: NodeStatus;
  dependsOn: string[];
  notes: string[];
  review?: string | null;
  description: string;
  modules: string[];
  sessionIds: string[];
  priority: number;
  targetPath?: string | null;
  splitDepth: number;
  invalidStatementStreak: number;
  feedbacks: CardFeedbackView[];
  parentCardCode?: string | null;
  createdBySplitId?: string | null;
  splitRolledBack?: boolean;
  completedByUsername?: string | null;
  completionDurationMs?: number | null;
}

export interface ProjectCardItem {
  code: string;
  title: string;
  cardKind: CardKind;
  status: NodeStatus;
  description: string;
  dependsOn: string[];
  ownedPaths: string[];
  targetPath?: string | null;
  updatedAt: number;
}

export interface SessionSummary {
  id: string;
  task: string;
  state: string;
  username?: string | null;
  displayName?: string | null;
  email?: string | null;
  expiresAt?: string | null;
}

export interface ActiveClaimRow {
  sessionId: string;
  projectId: string;
  cardCode: string;
  cardTitle: string;
  state: string;
  ownerUsername: string;
  ownerDisplayName: string;
  createdAt: number;
}

export interface Snapshot {
  stateVersion: number;
  generatedAt: string;
  project: SnapshotProject;
  nodes: ProgressNode[];
  edges: { source: string; target: string }[];
  modules: LeanModule[];
  sessions: SessionSummary[];
  warnings: string[];
  codeStats: ProjectCodeStats;
}

export interface ProjectDocument {
  path: string;
  kind: "lean" | "tex" | "markdown" | "json";
  content: string;
  totalLines: number;
  contentHash: string;
}

export interface ModuleSearchResponse {
  ids: string[];
}

export interface OpsJobRow {
  id: string;
  projectId: string;
  cardCode: string;
  cardTitle: string;
  sessionId?: string | null;
  kind: JobKind;
  state: string;
  phase: string;
  ownerUsername?: string | null;
  ownerDisplayName?: string | null;
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  slotIndex?: number | null;
  targetPath?: string | null;
  attempt: number;
  rebaseAttempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
  buildSeedUsed: boolean;
  publishedRevisionSeq?: number | null;
  logExcerpt?: string | null;
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  durationMs?: number | null;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
  activeStepLabel?: string | null;
  activeStepProgressCurrent?: number | null;
  activeStepProgressTotal?: number | null;
  activeStepProgressUnit?: string | null;
}

export interface OperationsSnapshot {
  observedAt: number;
  totalSlots: number;
  onlineWorkers: number;
  warnings: string[];
  formalActive: OpsJobRow[];
  formalRecent: OpsJobRow[];
  ordinaryActive: OpsJobRow[];
  ordinaryRecent: OpsJobRow[];
  claims: ActiveClaimRow[];
}

export interface MonitorCurrent {
  cpu?: number | null;
  memory?: number | null;
  disk?: number | null;
  rx?: number | null;
  tx?: number | null;
}
export interface MonitorPoint extends MonitorCurrent { t: number; }
export interface MonitorNetworkTotals {
  rxBytes: number;
  txBytes: number;
  totalBytes: number;
  coveredSeconds: number;
  periodSeconds: number;
}
export interface MonitorCapacity { cpus: number; memoryTotal: number; memoryAvailable: number; diskUsed: number; diskTotal: number; }

export interface MonitorNode {
  id: string;
  nodeName: string;
  label: string;
  isBuiltinCentral: boolean;
  ip?: string | null;
  hostname?: string | null;
  online: boolean;
  enabled: boolean;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  configuredSlots: number;
  busySlots: number;
  lastSeenAt?: number | null;
  current: MonitorCurrent;
  capacity: MonitorCapacity;
  networkTotals?: MonitorNetworkTotals | null;
  history: MonitorPoint[];
  activeJobs: OpsJobRow[];
  recentJobs: OpsJobRow[];
}

export interface MonitorSnapshot {
  now: number;
  range: "1h" | "6h" | "24h" | "3d";
  bucket: number;
  totalSlots: number;
  queuedAcceptanceCount: number;
  queuedDiagnosticCount: number;
  nodes: MonitorNode[];
  unassignedJobs: OpsJobRow[];
  idleClaims: ActiveClaimRow[];
}

export interface QueueMeasure { n: number; mean?: number | null; p90?: number | null; }
export interface QueueWindowSummary {
  total: number;
  success: number;
  wait: QueueMeasure;
  run: QueueMeasure;
  prepareMean?: number | null;
  buildMean?: number | null;
  auditMean?: number | null;
}
export interface NodeThroughputStats {
  nodeId?: string | null;
  nodeName: string;
  total: number;
  passed: number;
  failed: number;
  avgDurationSec?: number | null;
  p90DurationSec?: number | null;
}
export interface SlowJobEntry {
  id: string;
  projectId: string;
  cardCode: string;
  state: string;
  ownerUsername?: string | null;
  workerNodeName?: string | null;
  targetPath?: string | null;
  retried: boolean;
  finishedAt: number;
  waitSec?: number | null;
  runSec?: number | null;
  totalSec?: number | null;
  prepareSec?: number | null;
  buildSec?: number | null;
  auditSec?: number | null;
}
export interface ActiveJobBrief {
  projectId: string;
  cardCode: string;
  state: string;
  phase: string;
  createdAt: number;
  startedAt?: number | null;
}
export interface QueueMetricsWindow {
  formal: QueueWindowSummary;
  ordinary: QueueWindowSummary;
  formalSlowJobs: SlowJobEntry[];
  ordinarySlowJobs: SlowJobEntry[];
  nodeStats: NodeThroughputStats[];
}
export interface QueueMetricsResponse {
  at: number;
  formalActive: ActiveJobBrief[];
  ordinaryActive: ActiveJobBrief[];
  windows: Record<string, QueueMetricsWindow>;
}

export interface LeaderboardEntry {
  rank: number;
  userId: number;
  username: string;
  displayName: string;
  email?: string | null;
  completedCount: number;
  timedCount: number;
  totalDurationMs: number;
  avgDurationMs?: number | null;
  lastCompletedAt?: string | null;
  kindCounts: Record<string, number>;
}
export interface LeaderboardResponse {
  scope: "project" | "all" | string;
  projectId?: string | null;
  projectTitle?: string | null;
  generatedAt: string;
  totalCompleted: number;
  entries: LeaderboardEntry[];
}
export interface LeaderboardTaskItem {
  projectId: string;
  cardCode: string;
  title: string;
  kind: string;
  durationMs?: number | null;
  completedAt?: string | null;
}
export interface LeaderboardUserTasksResponse {
  page: number;
  total: number;
  totalPages: number;
  items: LeaderboardTaskItem[];
}
