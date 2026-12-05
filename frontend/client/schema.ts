export interface ApiResponse<T> {
  code: number;
  subStatus: number;
  message: string;
  data: T;
}

export interface Slice<T> {
  totalSize: number;
  begin: number;
  count: number;
  list: T[];
}

export interface UserDto {
  id: number;
  username: string;
  displayName: string;
  email: string | null;
  permission: "USER" | "ADMIN";
  canCreateCard: boolean;
  canSplitCard: boolean;
  canApproveTerminal: boolean;
  workUuid: string;
  createdAt: string;
}

export interface UserProfile extends UserDto {
  activeSessionsCount: number;
  workerNodesCount: number;
}

export interface AdminUserView extends UserDto {
  disabled: boolean;
  updatedAt: string;
}

export interface AuthSiteConfig {
  projectName: string;
  allowSelfRegister: boolean;
  inviteCodeRequired: boolean;
  publicDashboardRead: boolean;
}

export interface AuthResponse {
  token: string;
  expiresAt: string;
  user: UserDto;
}

export interface ProjectPolicyConfig {
  maxChildrenPerSplit: number;
  maxSplitDepth: number;
  invalidStatementThreshold: number;
  deduplicateInvalidBySameUser: boolean;
  requireTerminalApproval: boolean;
  autoRollbackGenesis: boolean;
  requireCardNotes: boolean;
  allowSorryPaths: string[];
}

export interface ProjectSummary {
  id: string;
  slug: string;
  title: string;
  goal: string;
  overviewPath: string;
  status: "INITIALIZING" | "ACTIVE" | "COMPLETED" | "ARCHIVED";
  leanToolchain: string;
  runtimeEnvHash: string;
  config: ProjectPolicyConfig;
  genesisCardId?: string | null;
  terminalCardId?: string | null;
  headRevisionSeq: number;
  completedCards: number;
  totalCards: number;
  activeSessions: number;
  readyWorkers: number;
  createdAt: string;
  updatedAt: string;
}

export interface ProjectListResponse {
  projects: ProjectSummary[];
}

export interface DocsFileEntry {
  path: string;
  name: string;
  type: "FILE" | "DIRECTORY";
  size: number;
  owned: boolean;
}

export interface ApprovalReviewFile {
  path: string;
  content: string;
  sha256: string;
  size: number;
}

export interface ApprovalSpecCardBrief {
  code: string;
  title: string;
  status: string;
  ownedPaths: string[];
  targetPath?: string | null;
}

export type NodeStatus =
  | "completed"
  | "active"
  | "ready"
  | "blocked"
  | "planned"
  | "design"
  | "error"
  | "pending_approval"
  | "needs_human_review"
  | "rolled_back"
  | "archived";

export type CardKind = "GENESIS" | "TERMINAL" | "SPEC" | "PROOF" | "MATH" | "DESIGN" | "MAINTENANCE";

export type JobKind = "LEAN" | "CHECK" | "ACCEPTANCE" | "SPLIT_TYPECHECK" | "TERMINAL_TYPECHECK";

export interface LeanDeclaration {
  name: string;
  shortName: string;
  kind: string;
  signature: string;
  line: number;
  endLine: number;
  private: boolean;
  docstring?: string;
  context?: string[];
}

export interface LeanModule {
  id: string;
  path: string;
  imports: string[];
  declarations: LeanDeclaration[];
  taskIds: string[];
  blobHash?: string;
  declarationCount?: number;
  declarationIndex?: { name: string; line: number }[];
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
    id: string;
    projectId: string;
    code: string;
    title: string;
    kind: string;
    status: string;
    scope: string;
    description: string;
    ownedPaths: string[];
    targetPath?: string | null;
    targetCode?: string | null;
    feedbacks: CardFeedbackView[];
    reviewSummary?: string | null;
  };
  targetFile?: ApprovalReviewFile | null;
  specFiles: ApprovalReviewFile[];
  specCards: ApprovalSpecCardBrief[];
  genesisReview?: string | null;
}

export interface WorkerNodeView {
  id: string;
  ownerUserId: number | null;
  ownerUsername: string;
  nodeName: string;
  label: string;
  isBuiltinCentral?: boolean;
  online: boolean;
  enabled: boolean;
  configuredSlots: number;
  hardwareMaxSlots: number;
  busySlots: number;
  allowDiagnostic: boolean;
  allowAcceptance: boolean;
  preferRemoteForDiagnostic?: boolean;
  runtimeMatched: boolean;
  readyEnvs?: string[];
  preparingEnvs?: string[];
  failedEnvs?: Record<string, string>;
  envVersions?: Record<string, string>;
  leanVersion?: string | null;
  hostname?: string | null;
  remoteAddress?: string | null;
  sandboxed: boolean;
  cpuCores?: number | null;
  memoryTotalBytes?: number | null;
  diskTotalBytes?: number | null;
  canEditSlots: boolean;
  canEditRoles: boolean;
  lastSeenAt?: string | null;
}

export interface ProgressNode {
  id: string;
  title: string;
  cardKind: CardKind;
  group: string;
  status: NodeStatus;
  dependsOn: string[];
  paths: string[];
  notes: string[];
  review?: string | null;
  validation?: { exitCode: number | null; checkedAt?: string | null } | null;
  scope: string;
  modules: string[];
  sessionIds: string[];
  priority: number;
  targetPath?: string | null;
  splitDepth: number;
  invalidStatementStreak: number;
  feedbackCount: number;
  feedbacks: CardFeedbackView[];
}

export interface ProjectCardItem {
  code: string;
  title: string;
  cardKind: CardKind;
  group: string;
  status: NodeStatus;
  scope: string;
  priority: number;
  dependsOn: string[];
  ownedPaths: string[];
  targetPath?: string | null;
  splitDepth: number;
  invalidStatementStreak: number;
}

export interface SessionSummary {
  id: string;
  task: string;
  title: string;
  state: string;
  participantId?: string | null;
  username?: string | null;
  displayName?: string | null;
  email?: string | null;
  projectId?: string | null;
  createdAt?: string | null;
  updatedAt?: string | null;
  lastActivityAt?: string | null;
  expiresAt?: string | null;
}

export interface ActiveClaimRow {
  sessionId: string;
  projectId: string;
  projectTitle: string;
  cardCode: string;
  cardTitle: string;
  cardKind: string;
  state: string;
  ownerUsername: string;
  ownerDisplayName: string;
  ownerEmail?: string | null;
  createdAt: string;
  updatedAt: string;
  expiresAt: string;
}

export interface SnapshotProject {
  id: string;
  slug: string;
  title: string;
  goal: string;
  status: "INITIALIZING" | "ACTIVE" | "COMPLETED" | "ARCHIVED";
  leanToolchain: string;
  runtimeEnvHash: string;
  headRevisionSeq: number;
}

export interface Snapshot {
  stateVersion: number;
  generatedAt: string;
  project: SnapshotProject;
  nodes: ProgressNode[];
  edges: { source: string; target: string; kind: string }[];
  modules: LeanModule[];
  sessions: SessionSummary[];
  warnings: string[];
}

export interface ProjectDocument {
  path: string;
  kind: "lean" | "tex" | "markdown" | "json";
  content: string;
  line: number;
  totalLines: number;
  contentHash: string;
}

export interface OpsJobRow {
  id: string;
  projectId: string;
  cardCode: string;
  cardTitle: string;
  sessionId: string;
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
  publishedRevisionId?: string | null;
  logExcerpt?: string | null;
  createdAt: number;
  startedAt?: number | null;
  finishedAt?: number | null;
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

export interface MonitorPoint {
  t: number;
  cpu?: number | null;
  memory?: number | null;
  disk?: number | null;
}

export interface MonitorCurrent {
  cpu?: number | null;
  memory?: number | null;
  disk?: number | null;
}

export interface MonitorCapacity {
  cpus: number;
  memoryTotal: number;
  memoryAvailable: number;
  diskUsed: number;
  diskTotal: number;
}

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
  sampledAt: number;
  lastSeenAt?: number | null;
  current: MonitorCurrent;
  capacity: MonitorCapacity;
  history: MonitorPoint[];
  activeJobs: OpsJobRow[];
  recentJobs: OpsJobRow[];
}

export interface MonitorSnapshot {
  now: number;
  range: "1h" | "5h" | "1d" | "3d";
  bucket: number;
  totalSlots: number;
  queuedAcceptanceCount: number;
  queuedDiagnosticCount: number;
  nodes: MonitorNode[];
  unassignedJobs: OpsJobRow[];
  idleClaims: ActiveClaimRow[];
}

export interface QueueMeasure {
  n: number;
  mean?: number | null;
  p90?: number | null;
}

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
  kind: JobKind;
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
  formalActive: OpsJobRow[];
  ordinaryActive: OpsJobRow[];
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
  unattributedCount: number;
  entries: LeaderboardEntry[];
}

export interface LeaderboardTaskItem {
  projectId: string;
  projectTitle: string;
  cardCode: string;
  title: string;
  kind: string;
  status: string;
  durationMs?: number | null;
  completedAt?: string | null;
}

export interface LeaderboardUserTasksResponse {
  userId: number;
  username: string;
  displayName: string;
  email?: string | null;
  scope: string;
  projectId?: string | null;
  page: number;
  pageSize: number;
  total: number;
  totalPages: number;
  items: LeaderboardTaskItem[];
}
