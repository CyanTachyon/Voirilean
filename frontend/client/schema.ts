export interface ApiResponse<T> { code: number; subStatus: number; message: string; data: T; }
export interface Slice<T> { totalSize: number; begin: number; count: number; list: T[]; }

export interface UserMcpProfile {
  mcpUrl: string;
  secretUrl: string;
  mcpToken: string;
}

export interface UserProfile {
  id: number;
  username: string;
  displayName: string;
  email: string | null;
  permission: "USER" | "ADMIN";
  canCreateProject: boolean;
  workUuid: string;
  adminProjectIds: string[];
  activeSessionsCount?: number | null;
  workerNodesCount?: number | null;
  mcp?: UserMcpProfile | null;
}
export interface WorkerBundlePlatformView {
  id: string;
  label: string;
  osFamily: "linux" | "macos" | "windows" | "any" | string;
  includesJre: boolean;
  status: "READY" | "DOWNLOADING" | "PENDING" | "FAILED" | string;
  jreVersion?: string | null;
  estimatedBundleBytes?: number | null;
  error?: string | null;
}
export interface WorkerBundleStatusResponse {
  enabled: boolean;
  jarAvailable: boolean;
  serverUrl: string;
  suggestedNodeName: string;
  platforms: WorkerBundlePlatformView[];
}
export interface AdminUserView extends Omit<UserProfile, "workUuid" | "email" | "activeSessionsCount" | "workerNodesCount"> { disabled: boolean; }
export interface AuthSiteConfig { allowSelfRegister: boolean; inviteCodeRequired: boolean; }
export interface AuthResponse { token: string; user: UserProfile; }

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
  requestedByUsername?: string | null;
  requestedByDisplayName?: string | null;
  sessionId?: string | null;
  cardCode?: string | null;
  reviewedByUsername?: string | null;
  reviewNote?: string | null;
  createdAt: string;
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

export interface ProjectAdminUserBrief {
  userId: number;
  username: string;
  displayName: string;
}

export interface ProjectAdminListResponse {
  projectId: string;
  admins: ProjectAdminMemberView[];
  globalAdmins: ProjectAdminUserBrief[];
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
  notePaths: string[];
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
  givenUpSessions: number;
  timedOutSessions: number;
  rolledBackSessions: number;
  invalidStatementUnresolved: number;
  invalidStatementThreshold: number;
  deduplicateInvalidBySameUser: boolean;
}

export interface PanelCardSessionItem {
  id: string;
  state: string;
  username?: string | null;
  displayName?: string | null;
  email?: string | null;
  failureReason?: string | null;
  feedbackId?: string | null;
  feedbackKind?: string | null;
  feedbackReason?: string | null;
  jobCount: number;
  lastJobKind?: string | null;
  lastJobState?: string | null;
  createdAt: string;
  endedAt?: string | null;
  durationMs?: number | null;
}

export interface JobTimingFields {
  waitMs?: number | null;
  prepareMs?: number | null;
  buildMs?: number | null;
  auditMs?: number | null;
  durationMs?: number | null;
}

export interface PanelSessionJobItem extends JobTimingFields {
  id: string;
  kind: JobKind;
  state: string;
  phase: string;
  targetPaths: string[];
  workerNodeName?: string | null;
  slotIndex?: number | null;
  buildSeedUsed: boolean;
  publishedRevisionSeq?: number | null;
  attempt: number;
  rebaseAttempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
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

export interface JobAttemptRecord extends JobTimingFields {
  attempt: number;
  rebaseAttempt: number;
  state: string;
  phase: string;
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
  steps: JobStepRecord[];
}

export interface PanelJobDetailResponse {
  job: OpsJobRow;
  projectTitle: string;
  targetPaths: string[];
  targetMainlineRevisionSeq?: number | null;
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

export interface JobProgressSseEvent {
  jobId: string;
  attempt: number;
  phase: string;
  activeStepLabel?: string | null;
  activeStepProgressCurrent?: number | null;
  activeStepProgressTotal?: number | null;
  activeStepProgressUnit?: string | null;
  steps: JobStepRecord[];
  hasNewLog: boolean;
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
  parentCard?: PanelCardRef | null;
  siblings: PanelCardRef[];
  dependsOn: PanelCardRef[];
  dependents: PanelCardRef[];
  completedByUsername?: string | null;
  completedByDisplayName?: string | null;
  completedAt?: string | null;
  completionDurationMs?: number | null;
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
  canEditSlots: boolean;
  canEditRoles: boolean;
}

export interface ProgressNode {
  id: string;
  title: string;
  cardKind: CardKind;
  status: NodeStatus;
  priority: number;
  splitDepth: number;
  parentCardCode?: string | null;
  splitRolledBack?: boolean;
}

export interface ProjectCardItem {
  code: string;
  title: string;
  cardKind: CardKind;
  status: NodeStatus;
  dependsOn: string[];
  ownedPaths: string[];
  targetPath?: string | null;
  updatedAt: number;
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
  warnings: string[];
  codeStats: ProjectCodeStats;
}

export interface ProjectDocument {
  path: string;
  kind: "lean" | "tex" | "markdown" | "json";
  content: string;
}

export interface ModuleSearchResponse {
  ids: string[];
}

export interface OpsJobRow extends JobTimingFields {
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
  workerNodeName?: string | null;
  slotIndex?: number | null;
  targetPath?: string | null;
  attempt: number;
  rebaseAttempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
  buildSeedUsed: boolean;
  publishedRevisionSeq?: number | null;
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
  activeJobs: OpsJobRow[];
  recentJobs: Slice<OpsJobRow>;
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
}
export interface MonitorCapacity { cpus: number; memoryTotal: number; memoryAvailable: number; diskUsed: number; diskTotal: number; }

export interface MonitorNode {
  id: string;
  nodeName: string;
  label: string;
  isBuiltinCentral: boolean;
  ip?: string | null;
  online: boolean;
  enabled: boolean;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  configuredSlots: number;
  busySlots: number;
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
  sessionId?: string | null;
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
export interface QueueMetricsWindow {
  formal: QueueWindowSummary;
  ordinary: QueueWindowSummary;
  formalSlowJobs: SlowJobEntry[];
  ordinarySlowJobs: SlowJobEntry[];
  nodeStats: NodeThroughputStats[];
}
export interface QueueMetricsResponse {
  at: number;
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

export interface GitRemoteConfig {
  name: string;
  url: string;
  branch?: string | null;
  username: string;
  token?: string | null;
  hasToken?: boolean;
  clearToken?: boolean;
  forcePush: boolean;
  enabled: boolean;
}
export interface ProjectGitConfig {
  enabled: boolean;
  branch: string;
  systemUserName: string;
  systemUserEmail: string;
  remotes: GitRemoteConfig[];
}
export interface GitRemotePushState {
  lastPushedCommitSha?: string | null;
  lastPushedAt?: string | null;
  lastError?: string | null;
}
export interface ProjectGitState {
  lastCommittedRevisionSeq: number;
  lastCommitSha?: string | null;
  lastCommittedAt?: string | null;
  lastCommitError?: string | null;
  remoteStates: Record<string, GitRemotePushState>;
}
export interface ProjectGitView {
  config: ProjectGitConfig;
  state: ProjectGitState;
}
