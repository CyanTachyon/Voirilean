export type NodeStatus =
  | "completed"
  | "active"
  | "ready"
  | "blocked"
  | "planned"
  | "partial"
  | "design"
  | "error"
  | "pending_approval"
  | "needs_human_review"
  | "rolled_back"
  | "archived";

export type CardKind = "GENESIS" | "TERMINAL" | "SPEC" | "PROOF" | "MATH" | "DESIGN" | "MAINTENANCE";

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
  sourceFingerprint?: string;
  declarationCount?: number;
  declarationIndex?: { name: string; line: number }[];
}

export interface CardFeedbackView {
  id: string;
  kind: "GIVE_UP" | "INVALID_STATEMENT" | "ROLLBACK_NOTICE" | "HUMAN_NOTE";
  reason?: string | null;
  message: string;
  byUsername?: string | null;
  resolvedByRollback: boolean;
  createdAt: string;
}

export interface ProgressNode {
  id: string;
  title: string;
  kind: "task" | "milestone";
  cardKind?: CardKind;
  group: string;
  status: NodeStatus;
  dependsOn: string[];
  paths: string[];
  card?: string;
  notes: string[];
  review?: string;
  resultPath?: string;
  validation?: { exitCode: number | null; checkedAt?: string; command: string[] };
  scope: string;
  modules: string[];
  sessionIds: string[];
  children: string[];
  evidence: string[];
  priority?: number;
  campaign?: string;
  targetPath?: string | null;
  targetSha256?: string | null;
  splitDepth?: number;
  invalidStatementStreak?: number;
  feedbackCount?: number;
  feedbacks?: CardFeedbackView[];
}

export interface SessionSummary {
  id: string;
  task: string;
  title: string;
  state: string;
  platform: string;
  author?: { name: string; email: string };
  participantId?: string;
  username?: string | null;
  displayName?: string | null;
  projectId?: string | null;
  clientId?: string;
  createdAt?: string;
  updatedAt?: string;
  lastActivityAt?: string | null;
  expiresAt?: string | null;
  commit?: string;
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

export interface OpsQueueRow {
  id: string;
  task: string | null;
  projectId?: string | null;
  cardCode?: string | null;
  session: string;
  owner: string | null;
  state: string;
  phase: string | null;
  sequence: number | null;
  enter: number | null;
  submitted: number | null;
  start: number | null;
  end: number | null;
  node: string | null;
  slot: number | null;
  path: string | null;
  commit: string | null;
  exit: number | null;
  source: string | null;
}

export interface ProgressEvent {
  id: string;
  task: string;
  title: string;
  type: "integrated" | "session";
  at: string;
  detail: string;
  commit?: string;
}

export interface CampaignSummary {
  id: string;
  title: string;
  goal: string;
  document: string;
  taskIds: string[];
  phaseIds: string[];
  readyTaskIds: string[];
  blockedTaskIds: string[];
  activeTaskIds: string[];
  pendingTaskIds: string[];
  gates: { id: string; title: string; task_ids: string[]; description: string; status: "pending" | "design-complete" }[];
}

export interface Snapshot {
  version: number;
  fingerprint: string;
  sourceFingerprint?: string;
  generatedAt: string;
  project: {
    id: string;
    slug: string;
    name: string;
    title: string;
    goal: string;
    status: "INITIALIZING" | "ACTIVE" | "COMPLETED" | "ARCHIVED";
    root: string;
    leanToolchain: string;
    runtimeLockSha256: string;
    head: string;
    scope: string;
  };
  consistency: { state: "stable" | "publishing" | "degraded"; message: string; lastStableAt?: string };
  stats: { tasks: number; completed: number; active: number; ready: number; blocked: number; planned: number; design: number; modules: number; declarations: number };
  nodes: ProgressNode[];
  edges: { source: string; target: string; kind: "dependency" | "contains" }[];
  modules: LeanModule[];
  sessions: SessionSummary[];
  events: ProgressEvent[];
  warnings: string[];
  campaign?: CampaignSummary;
}

export interface ProjectDocument {
  path: string;
  kind: "lean" | "tex" | "markdown" | "json";
  content: string;
  line: number;
  totalLines: number;
  fingerprint: string;
}

export interface OperationsSnapshot {
  revision: string;
  observed_at: string;
  at?: number;
  policy: {
    mode: string;
    label: string;
    agent_wip_limit: number | null;
    helper_slots: number;
    central_threads: number;
    changed_at?: string;
    changed_by?: { name?: string };
    reason?: string;
  };
  counts: Record<string, number>;
  finish_queue: number;
  jobs: {
    id: string;
    session: string;
    task?: string;
    kind: string;
    path?: string;
    state: string;
    phase?: string;
    node?: string;
    slot?: number;
    attempt?: number;
    next_action: string;
    source_key: string;
    target_sha?: string;
    exit_code?: number;
    submitted_at?: string;
    started_at?: string;
    dispatch_at?: string;
    finished_at?: string;
    worker?: { reason?: string; build_seed?: string; build_cache?: string };
    requeue_history?: { reason: string; node?: string; at: string }[];
  }[];
  sessions: {
    id: string;
    task: string;
    state: string;
    phase: string;
    phase_label: string;
    next_action: string;
    validation_log?: string;
    commit?: string;
    finish_job?: string;
    finish_state?: string;
    queue_position?: number;
    submitted_at?: string;
    validation_updated_at?: string;
    validation_bytes?: number;
    progress_line?: string;
  }[];
  finish_counts?: { queued: number; running: number; attention: number };
  nodes: { id: string; active_jobs: string[]; policy_transition: boolean }[];
  warnings: string[];
  formal_active?: OpsQueueRow[];
  formal_recent?: OpsQueueRow[];
  ordinary_active?: OpsQueueRow[];
  ordinary_recent?: OpsQueueRow[];
  claims?: ActiveClaimRow[];
}
