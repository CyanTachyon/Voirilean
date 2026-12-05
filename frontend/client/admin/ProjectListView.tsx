import { Settings } from "lucide-react";
import type { ProjectSummary } from "../schema";

export function ProjectListView({
  projects,
  onOpenProject,
}: {
  projects: ProjectSummary[];
  onOpenProject: (project: ProjectSummary) => void;
}) {
  return (
    <div className="vl-project-grid">
      {projects.length === 0 ? (
        <div className="vl-card-box">
          <p className="muted">暂无形式化项目，请点击右上角「新建项目」创建一个项目。</p>
        </div>
      ) : (
        projects.map(p => {
          const pct = p.totalCards > 0 ? Math.round((p.completedCards / p.totalCards) * 100) : 0;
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
  );
}
