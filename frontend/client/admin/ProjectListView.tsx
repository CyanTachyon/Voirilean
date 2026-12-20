import { BookOpen, Code2, Eye, Plus, Settings } from "lucide-react";
import { isProjectAdmin } from "../domain";
import type { ProjectSummary, UserProfile } from "../schema";

export function ProjectListView({
  projects,
  user = null,
  canCreateProject = false,
  onCreateProject,
  onOpenProject,
}: {
  projects: ProjectSummary[];
  user?: UserProfile | null;
  canCreateProject?: boolean;
  onCreateProject?: () => void;
  onOpenProject: (project: ProjectSummary) => void;
}) {
  const totals = projects.reduce(
    (acc, p) => {
      acc.completed += p.completedCards;
      acc.totalCards += p.totalCards;
      acc.leanTotalLines += p.codeStats.leanTotalLines;
      acc.leanCodeLines += p.codeStats.leanCodeLines;
      acc.theorems += p.codeStats.theorems;
      acc.declarations += p.codeStats.declarations;
      acc.noteFiles += p.codeStats.noteFiles;
      return acc;
    },
    { completed: 0, totalCards: 0, leanTotalLines: 0, leanCodeLines: 0, theorems: 0, declarations: 0, noteFiles: 0 },
  );

  return (
    <>
      {projects.length > 0 && (
        <div className="vl-platform-stats-strip" aria-label="项目规模汇总">
          <div className="vl-platform-stat">
            <span>全部项目</span>
            <strong>{projects.length}</strong>
          </div>
          <div className="vl-platform-stat">
            <span>完成卡片</span>
            <strong>{totals.completed} / {totals.totalCards}</strong>
          </div>
          <div className="vl-platform-stat">
            <span>累计 Lean 代码</span>
            <strong>{totals.leanTotalLines.toLocaleString()} 行</strong>
            <small>净代码 {totals.leanCodeLines.toLocaleString()} 行</small>
          </div>
          <div className="vl-platform-stat">
            <span>定理 / 声明</span>
            <strong>{totals.theorems.toLocaleString()} / {totals.declarations.toLocaleString()}</strong>
            <small>TeX 笔记 {totals.noteFiles} 篇</small>
          </div>
        </div>
      )}
      {canCreateProject && onCreateProject && (
        <div className="vl-drive-toolbar">
          <span className="muted" style={{ fontSize: 13 }}>项目列表 ({projects.length})</span>
          <button type="button" className="vl-btn primary" onClick={onCreateProject}>
            <Plus size={15} /> 新建项目
          </button>
        </div>
      )}
      <div className="vl-project-grid">
        {projects.length === 0 ? (
          <div className="vl-card-box">
            <p className="muted">
              {canCreateProject
                ? "暂无形式化项目，请点击上方「新建项目」创建一个项目。"
                : "暂无形式化项目。"}
            </p>
          </div>
        ) : (
          projects.map(p => {
            const pct = p.totalCards > 0 ? Math.round((p.completedCards / p.totalCards) * 100) : 0;
            const cs = p.codeStats;
            const canManage = isProjectAdmin(user, p.id);
            return (
              <article
                key={p.id}
                className="vl-project-card"
                role="button"
                tabIndex={0}
                style={{ cursor: "pointer" }}
                onClick={() => onOpenProject(p)}
                onKeyDown={e => {
                  if (e.target !== e.currentTarget) return;
                  if (e.key === "Enter" || e.key === " ") {
                    e.preventDefault();
                    onOpenProject(p);
                  }
                }}
              >
                <div className="vl-project-item-head">
                  <div>
                    <strong>{p.title}</strong>
                    <code style={{ marginLeft: 8 }}>{p.slug}</code>
                  </div>
                  <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
                    {canManage ? (
                      <span className="vl-badge vl-badge-project-admin">可管理</span>
                    ) : (
                      <span className="vl-badge">只读</span>
                    )}
                    <span className="vl-badge">{p.status}</span>
                  </div>
                </div>
                <p>{p.goal}</p>
                <div className="vl-progress-track" aria-hidden="true">
                  <div className="vl-progress-fill" style={{ width: `${pct}%` }} />
                </div>
                <div className="vl-project-meta">
                  <span>Toolchain: {p.leanToolchain}</span>
                  <span>卡片进度: {p.completedCards}/{p.totalCards}</span>
                  <span>活跃会话: {p.activeSessions}</span>
                  <span>就绪节点: {p.readyWorkers}</span>
                  <span>Revision #{p.headRevisionSeq}</span>
                </div>
                <div className="vl-project-code-meta">
                  <span>
                    <Code2 size={12} /> Lean {cs.leanTotalLines.toLocaleString()} 行（净 {cs.leanCodeLines.toLocaleString()} · {cs.leanFiles} 模块）
                  </span>
                  <span>定理 {cs.theorems} / 声明 {cs.declarations}</span>
                  <span><BookOpen size={12} /> TeX {cs.noteFiles} 篇（{cs.noteLines.toLocaleString()} 行）</span>
                </div>
                <div className="vl-project-item-actions" onClick={e => e.stopPropagation()}>
                  <button type="button" className={canManage ? "vl-btn primary" : "vl-btn"} onClick={() => onOpenProject(p)}>
                    {canManage ? <Settings size={13} /> : <Eye size={13} />} 进入项目配置
                  </button>
                </div>
              </article>
            );
          })
        )}
      </div>
    </>
  );
}
