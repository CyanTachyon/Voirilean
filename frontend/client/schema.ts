export interface ApiResponse<T> { code: number; subStatus: number; message: string; data: T; }
export interface Slice<T> { totalSize: number; begin: number; count: number; list: T[]; }

export interface UserMcpProfile {
  mcpUrl: string;
  secretUrl: string;
}

export interface UserProfile {
  id: number;
  username: string;
  displayName: string;
  email: string;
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
export interface AdminUserView extends Omit<UserProfile, "workUuid" | "activeSessionsCount" | "workerNodesCount" | "mcp"> { disabled: boolean; }
export interface AuthSiteConfig { allowSelfRegister: boolean; inviteCodeRequired: boolean; }
export interface EmailCodeSentResponse { cooldownSeconds: number; message: string; }
export interface AuthResponse { token: string; user: UserProfile; }

export interface McpServerConfig {
  name: string;
  enabled: boolean;
  url: string;
  headers: Record<string, string>;
  allowedTools: string[];
  timeoutSeconds: number;
}

export interface TestMcpServerResponse {
  ok: boolean;
  latencyMs: number;
  tools: Array<{ name: string; description?: string }>;
  error?: string | null;
}

export interface AdminSystemSettings {
  auth: { inviteCodeEnabled: boolean; inviteCode: string; inviteCodes: string[]; tokenValidityDays: number; publicDashboardRead: boolean; allowSelfRegister: boolean };
  mail: { host: string; port: number; security: "SSL" | "STARTTLS" | "NONE"; username: string; password: string; fromAddress: string; fromName: string; timeoutSeconds: number };
  system: { workspaceVersion: number; publicBaseUrl: string; workerBundle: { enabled: boolean; platforms: string[]; downloadTimeoutSeconds: number } };
  sessions: { inactivityTimeoutSeconds: number; sweepIntervalSeconds: number; maxActiveSessionsGlobal: number; maxActiveSessionsPerUser: number; allowConcurrentJobsPerSession: boolean };
  jobs: { diagnosticTimeoutSeconds: number; splitTypecheckTimeoutSeconds: number; acceptanceTimeoutSeconds: number; maxDiagnosticRetries: number; workerHeartbeatTimeoutSeconds: number; artifactCacheMaxBytes: number; allowedAxioms: string[]; forbiddenTokens: string[] };
  files: { maxWriteBytes: number; maxDocUploadBytes: number; maxReadBytes: number; maxReadLines: number; maxListEntries: number; protectedPaths: string[]; scratchPrefix: string };
  agent: {
    enabled: boolean;
    maxConcurrentRunsPerUser: number;
    maxGlobalRuns: number;
    maxDurationMinutes: number;
    allowPrivateBaseUrl: boolean;
    autoResumeOnRestart: boolean;
    proxyUrl: string;
    noProxy: string[];
    webSearch: { provider: "NONE" | "DEEPSEEK" | "TAVILY" | "BRAVE" | "SEARXNG" | string; apiKey: string; baseUrl: string };
    mcpServers: McpServerConfig[];
  };
  logger: { matchers: string[]; whiteList: boolean; level: string; showLoggerName: boolean; logFileSaveTime: string };
  hasMailPassword: boolean;
  hasWebSearchApiKey: boolean;
  hasAgentEncryptionKey: boolean;
  clearMailPassword?: boolean;
  clearWebSearchApiKey?: boolean;
}

export interface ProjectPolicyConfig {
  maxChildrenPerSplit: number;
  maxSplitDepth: number;
  invalidStatementThreshold: number;
  tooHardThreshold: number;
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
  headLeanRevisionSeq: number;
  dependencies: ProjectDependencyView[];
  transitiveDependencies: ProjectDependencyView[];
  dependents: ProjectDependentBrief[];
  requests: ProjectDependencyRequestView[];
}

export interface SnapshotProject {
  id: string;
  title: string;
  pendingDependencyRequests?: number;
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

export interface ProjectSummary {
  id: string;
  moduleRoot: string;
  title: string;
  goal: string;
  status: "ACTIVE" | "COMPLETED" | "ARCHIVED";
  leanToolchain: string;
  headRevisionSeq: number;
  headLeanRevisionSeq?: number;
  dependencyCount?: number;
  pendingDependencyRequests?: number;
  dependencies?: ProjectDependencyBrief[];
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
  createdAt?: string | null;
}

export interface ProjectAdminListResponse {
  admins: ProjectAdminMemberView[];
  globalAdmins: ProjectAdminMemberView[];
}

export interface ProjectListResponse { projects: ProjectSummary[]; }
export interface DocsFileEntry { path: string; name: string; type: "FILE" | "DIRECTORY"; size: number; }
export interface ApprovalReviewFile { path: string; content: string; }
export interface ApprovalSpecCardBrief { code: string; status: string; ownedPaths: string[]; }

export type NodeStatus =
  | "completed" | "active" | "ready" | "blocked"
  | "pending_approval" | "needs_human_review" | "error" | "canceled";

export type CardKind = "GENESIS" | "TERMINAL" | "MILESTONE" | "SPEC" | "PROOF" | "MAINTENANCE";
export type JobKind = "LEAN" | "CHECK" | "ACCEPTANCE" | "REBUILD" | "SPLIT_TYPECHECK" | "TERMINAL_TYPECHECK" | "REFUTATION_CHECK";

export interface LeanDeclaration {
  name: string;
  shortName: string;
  kind: string;
  signature: string;
  line: number;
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
  abortedSessions: number;
  invalidStatementUnresolved: number;
  invalidStatementThreshold: number;
}

export interface PanelCardSessionItem {
  id: string;
  state: string;
  username?: string | null;
  displayName?: string | null;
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

export interface JobExecutionFields extends JobTimingFields {
  state: string;
  phase: string;
  workerNodeName?: string | null;
  attempt: number;
  exitCode?: number | null;
  failureReason?: string | null;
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
  failureReason?: string | null;
  createdAt: string;
  endedAt?: string | null;
  durationMs?: number | null;
  jobs: OpsJobRow[];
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

export interface JobAttemptRecord extends JobExecutionFields {
  logStartOffset: number;
  logEndOffset?: number | null;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
  steps: JobStepRecord[];
}

export interface PanelJobDetailResponse {
  job: OpsJobRow;
  targetPaths: string[];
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
  expired?: boolean;
}

export interface JobProgressSseEvent {
  jobId: string;
  attempt: number;
  phase: string;
  activeStepLabel?: string | null;
  activeStepProgressCurrent?: number | null;
  activeStepProgressTotal?: number | null;
  activeStepProgressUnit?: string | null;
  activeStepStartedAt?: number | null;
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
  ownerUserId: number;
  ownerUsername: string;
  ownerDisplayName: string;
  createdAt: number;
  agentRunId?: string | null;
  agentModel?: string | null;
}

export interface Snapshot {
  stateVersion: number;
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

export interface OpsJobRow extends JobExecutionFields {
  id: string;
  projectId: string;
  cardCode: string;
  cardTitle: string;
  sessionId?: string | null;
  kind: JobKind;
  ownerUsername?: string | null;
  ownerDisplayName?: string | null;
  targetPath?: string | null;
  publishedRevisionSeq?: number | null;
  autoDomino?: boolean;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
  activeStepLabel?: string | null;
  activeStepProgressCurrent?: number | null;
  activeStepProgressTotal?: number | null;
  activeStepProgressUnit?: string | null;
  activeStepStartedAt?: number | null;
  agentRunId?: string | null;
  agentModel?: string | null;
}

export interface ReadyCardRow {
  projectId: string;
  code: string;
  title: string;
  cardKind: CardKind;
  targetPath?: string | null;
  ownedPaths: string[];
  dependsOnCount: number;
  updatedAt: number;
}

export interface OperationsSnapshot {
  observedAt: number;
  totalSlots: number;
  onlineWorkers: number;
  warnings: string[];
  activeJobs: OpsJobRow[];
  claims: ActiveClaimRow[];
  readyCards: ReadyCardRow[];
  finishedJobsCount: number;
}

export interface MonitorPoint {
  t?: number | null;
  cpu?: number | null;
  memory?: number | null;
  disk?: number | null;
  rx?: number | null;
  tx?: number | null;
}
export interface MonitorNetworkTotals {
  rxBytes: number;
  txBytes: number;
}
export interface MonitorCapacity { cpus: number; memoryTotal: number; memoryAvailable: number; diskUsed: number; diskTotal: number; }

export interface MonitorActiveJob {
  id: string;
  projectId: string;
  cardCode: string;
  kind: JobKind;
  phase: string;
}

export interface WorkerCapacityConfig {
  memoryFraction: number;
  hostMemoryFloorBytes: number;
  maxCpuCores: number;
  maxJobSeconds: number;
  diagnosticCacheMaxBytes: number;
  verifiedSeedMaxBytes: number;
  blobCacheMaxBytes: number;
  dependencyCacheMaxBytes: number;
  remoteCacheSyncMinGapModules: number;
}

export interface MonitorNode {
  id: string;
  nodeName: string;
  label: string;
  isBuiltinCentral: boolean;
  ownerUsername?: string | null;
  ownerDisplayName?: string | null;
  osPlatform?: string | null;
  ip?: string | null;
  online: boolean;
  enabled: boolean;
  trusted: boolean;
  allowDiagnostic: boolean;
  allowTypecheck: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic: boolean;
  allowAgentSandbox: boolean;
  agentSandboxSlots: number;
  agentSandboxMemoryMb: number;
  agentSandboxCpuCores: number;
  agentSandboxPidsLimit: number;
  sandbox?: AgentSandboxSnapshot | null;
  configuredSlots: number;
  capacityConfig: WorkerCapacityConfig;
  busySlots: number;
  runtimeMatched: boolean;
  readyEnvs: string[];
  preparingEnvs: string[];
  failedEnvs: Record<string, string>;
  envVersions: Record<string, string>;
  canEditSlots: boolean;
  canEditRoles: boolean;
  current: MonitorPoint;
  capacity: MonitorCapacity;
  networkTotals?: MonitorNetworkTotals | null;
  history: MonitorPoint[];
  activeJobs: MonitorActiveJob[];
}

export interface MonitorSnapshot {
  now: number;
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

export interface ComputeLeaderboardEntry {
  rank: number;
  userId: number;
  username: string;
  displayName: string;
  leanJobCount: number;
  leanDurationMs: number;
  sandboxRoundCount: number;
  sandboxDurationMs: number;
  totalDurationMs: number;
}
export interface ComputeLeaderboardResponse {
  generatedAt: string;
  entries: ComputeLeaderboardEntry[];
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

export type LlmAuthType = "API_KEY" | "OAUTH";
export type AgentRunStatus = "QUEUED" | "STARTING" | "RUNNING" | "WAITING" | "COMPLETED" | "STOPPED" | "FAILED";

export interface CatalogModelInfo {
  id: string;
  name: string;
  reasoning: boolean;
  vision: boolean;
  contextWindow: number;
  thinkingLevels: string[];
}

export interface CatalogProviderView {
  id: string;
  name: string;
  baseUrl?: string | null;
  supportsApiKey: boolean;
  supportsOAuth: boolean;
  oauthLabel?: string | null;
  isSubscription: boolean;
  defaultModelId?: string | null;
  models: CatalogModelInfo[];
}

export interface OAuthFlowStatusView {
  flowId: string;
  provider: string;
  status: string;
  deviceCode?: string | null;
  verificationUri?: string | null;
  authUrl?: string | null;
  instructions?: string | null;
  promptMessage?: string | null;
  promptPlaceholder?: string | null;
  expiresInSeconds?: number | null;
  error?: string | null;
  profile?: UserLlmProfileView | null;
}

export interface AgentSandboxSnapshot {
  enabled: boolean;
  backend: string;
  maxSlots: number;
  activeSandboxIds: string[];
  imageReady: boolean;
}

export interface UserLlmProfileView {
  id: string;
  name: string;
  provider: string;
  authType: LlmAuthType;
  baseUrl?: string | null;
  userAgent?: string | null;
  keyHint: string;
  createdAt: string;
  updatedAt: string;
}

export interface TestLlmProfileResponse {
  ok: boolean;
  latencyMs: number;
  replyPreview?: string | null;
  error?: string | null;
}

export interface AgentSandboxNodeView {
  id: string;
  nodeName: string;
  backend: string;
  imageReady: boolean;
  configuredSlots: number;
  freeSlots: number;
  memoryMb: number;
  cpuCores: number;
  pidsLimit: number;
}

export interface AgentRunRoundMeta {
  round: number;
  projectId?: string | null;
  cardCode: string;
  sessionId?: string | null;
  workerNodeId?: string | null;
  status: string;
  startOffset: number;
  endOffset?: number | null;
  stepCount: number;
  totalTokens: number;
  startedAt?: string | null;
  finishedAt?: string | null;
}

export interface AgentRunSummary {
  id: string;
  userId: number;
  username?: string | null;
  projectId?: string | null;
  profileId?: string | null;
  profileName?: string | null;
  model?: string | null;
  reasoningEffort?: string | null;
  targetCardCode?: string | null;
  waitWhenIdle: boolean;
  autoGiveUpOnFailure: boolean;
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  sandboxId?: string | null;
  currentSessionId?: string | null;
  resumable?: boolean;
  status: AgentRunStatus;
  cardsCompleted: number;
  maxCards: number;
  stepCount: number;
  maxSteps: number;
  promptTokens: number;
  completionTokens: number;
  cachedTokens: number;
  cacheWriteTokens: number;
  contextTokens: number;
  contextWindow?: number | null;
  maxTotalTokens: number;
  maxDurationMinutes?: number;
  elapsedMs?: number;
  extraInstruction?: string | null;
  rounds: AgentRunRoundMeta[];
  stopReason?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  createdAt: string;
}

export interface AgentRunsPageResponse {
  runs: Slice<AgentRunSummary>;
  activeCount: number;
  totalCount: number;
}

export interface AgentRunEventDto {
  seq: number;
  ts: number;
  type: string;
  round?: number | null;
  step?: number | null;
  text?: string | null;
  toolName?: string | null;
  toolArgs?: string | null;
  toolResult?: string | null;
  isError: boolean;
  imageBase64?: string | null;
  imageMime?: string | null;
  promptTokens?: number | null;
  completionTokens?: number | null;
  cachedTokens?: number | null;
  cacheWriteTokens?: number | null;
  contextTokens?: number | null;
}

export interface AgentRunEventsSlice {
  runId: string;
  events: AgentRunEventDto[];
  nextOffset: number;
  earliestOffset: number;
  hasMoreEarlier: boolean;
  eof: boolean;
}

export interface AgentRunStepSseEvent {
  runId: string;
  status: AgentRunStatus;
  stepCount: number;
  cardsCompleted: number;
  promptTokens: number;
  completionTokens: number;
  cachedTokens: number;
  cacheWriteTokens: number;
  contextTokens: number;
  currentSessionId?: string | null;
  targetCardCode?: string | null;
  workerNodeId?: string | null;
  workerNodeName?: string | null;
  elapsedMs?: number | null;
  startedAt?: string | null;
  stopReason?: string | null;
  rounds?: AgentRunRoundMeta[] | null;
  event?: AgentRunEventDto | null;
}

export type UsageGranularity = "hour" | "day" | "week";
export interface TokenUsage { prompt: number; cached: number; cacheWrite: number; completion: number; }
export interface PlatformOverviewStats {
  code: ProjectCodeStats;
  projectsTotal: number; projectsActive: number; projectsCompleted: number; projectsArchived: number;
  cardsTotal: number; cardsCompleted: number; cardsActive: number; cardsReady: number;
  tokens: TokenUsage; totalSteps: number; totalAgentRuns: number;
  totalJobsFinished: number; totalJobDurationMs: number; activeContributors: number;
}
export interface UsageWindowMeta { granularity: UsageGranularity; range: string; from: number; to: number; tzOffset: number; isLatest: boolean; }
export interface UsageWindowSummary {
  cardsCompleted: number; cardsByKind: Record<string, number>; cardsDomino: number; cardsExternal: number;
  splitsApplied: number; refutationsPassed: number; tokens: TokenUsage; stepCount: number;
  jobsPassed: number; jobsFailed: number; jobsCancelled: number; jobDurationMs: number;
}
export interface UsageBucketPoint {
  bucketStart: number; cardsCompleted: number; cardsDomino: number; cardsByKind: Record<string, number>;
  jobsPassed: number; jobsFailed: number; stepCount: number; tokens: TokenUsage; tokensByModel: Record<string, number>;
}
export interface UsageModelBreakdown { model: string; cardsCompleted: number; stepCount: number; tokens: TokenUsage; }
export interface UsageUserBreakdown { userId: number; username: string; displayName: string; cardsCompleted: number; stepCount: number; totalTokens: number; jobsPassed: number; }
export interface UsageProjectBreakdown { projectId: string; projectTitle: string; projectStatus: string; cardsCompleted: number; totalTokens: number; leanCodeLines: number; }
export interface UsageFilterUserOption { id: number; username: string; displayName: string; }
export interface UsageStatsResponse {
  generatedAt: number; overview: PlatformOverviewStats; window: UsageWindowMeta;
  summary: UsageWindowSummary; prevSummary: UsageWindowSummary; topModels: string[];
  buckets: UsageBucketPoint[]; byModel: UsageModelBreakdown[]; byUser: UsageUserBreakdown[];
  byProject: UsageProjectBreakdown[]; availableUsers: UsageFilterUserOption[]; availableModels: string[];
}

export interface FrontierCardPulse {
  code: string;
  title: string;
  kind: CardKind | string;
  status: NodeStatus | string;
}

export interface ProjectPulseSummary {
  projectId: string;
  activeWeight: number;
  activeSessions: number;
  activeJobs: number;
  frontierCards: FrontierCardPulse[];
}

export interface GlobalPulseResponse {
  totalTokens: number;
  tokensPerHour: number;
  activeAgentsCount: number;
  onlineWorkersCount: number;
  activeJobsCount: number;
  totalCompletedCards: number;
  totalCards: number;
  projects: ProjectPulseSummary[];
}

export interface AdminInboxCardItem {
  projectId: string;
  projectTitle: string;
  cardCode: string;
  title: string;
  kind: CardKind;
  status: "PENDING_APPROVAL" | "NEEDS_HUMAN_REVIEW" | NodeStatus;
  updatedAt: string;
}

export interface AdminInboxDepRequestItem {
  id: string;
  projectId: string;
  projectTitle: string;
  dependsOnProjectId: string;
  reason: string;
  requestedByUsername?: string | null;
  createdAt: string;
}

export interface AdminInboxResponse {
  totalPendingCount: number;
  pendingCards: AdminInboxCardItem[];
  dependencyRequests: AdminInboxDepRequestItem[];
}
