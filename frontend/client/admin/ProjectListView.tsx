import { BookOpen, Code2, Settings } from "lucide-react";
import type { ProjectSummary } from "../schema";

export function ProjectListView({
  projects,
  canCreateProject = true,
  onOpenProject,
}: {
  projects: ProjectSummary[];
  canCreateProject?: boolean;
  onOpenProject: (project: ProjectSummary) => void;
}) {
  const totals = projects.reduce(
    (acc, p) => {
      acc.completed += p.completedCards;
      acc.totalCards += p.totalCards;
      acc.leanTotalLines += p.codeStats?.leanTotalLines ?? 0;
      acc.leanCodeLines += p.codeStats?.leanCodeLines ?? 0;
      acc.theorems += p.codeStats?.theorems ?? 0;
      acc.declarations += p.codeStats?.declarations ?? 0;
      acc.noteFiles += p.codeStats?.noteFiles ?? 0;
      return acc;
    },
    { completed: 0, totalCards: 0, leanTotalLines: 0, leanCodeLines: 0, theorems: 0, declarations: 0, noteFiles: 0 },
  );

  return (
    <>
      {projects.length > 0 && (
        <div className="vl-platform-stats-strip" aria-label="项目规模汇总">
          <div className="vl-platform-stat">
            <span>管理项目</span>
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
      <div className="vl-project-grid">
        {projects.length === 0 ? (
          <div className="vl-card-box">
            <p className="muted">
              {canCreateProject
                ? "暂无形式化项目，请点击右上角「新建项目」创建一个项目。"
                : "当前账号尚未被分配任何项目的管理权限。"}
            </p>
          </div>
        ) : (
          projects.map(p => {
            const pct = p.totalCards > 0 ? Math.round((p.completedCards / p.totalCards) * 100) : 0;
            const cs = p.codeStats;
            return (
              <article
                key={p.id}
                className="vl-project-card"
                onClick={() => onOpenProject(p)}
              >
                <div className="vl-project-item-head">
                  <div>
                    <strong>{p.title}</strong>
                    <code style={{ marginLeft: 8 }}>{p.slug}</code>
                  </div>
                  <span className="vl-badge">{p.status}</span>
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
                {cs && (
                  <div className="vl-project-code-meta">
                    <span>
                      <Code2 size={12} /> Lean {cs.leanTotalLines.toLocaleString()} 行（净 {cs.leanCodeLines.toLocaleString()} · {cs.leanFiles} 模块）
                    </span>
                    <span>定理 {cs.theorems} / 声明 {cs.declarations}</span>
                    <span><BookOpen size={12} /> TeX {cs.noteFiles} 篇（{cs.noteLines.toLocaleString()} 行）</span>
                  </div>
                )}
                <div className="vl-project-item-actions" onClick={e => e.stopPropagation()}>
                  <button type="button" className="vl-btn primary" onClick={() => onOpenProject(p)}>
                    <Settings size={13} /> 进入项目配置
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
