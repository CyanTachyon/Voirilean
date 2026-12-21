import { useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  Code2,
  Cpu,
  Download,
  Moon,
  Orbit,
  Search,
  Shield,
  Sun,
  Users,
  X,
} from "lucide-react";
import { apiFetch } from "./api";
import { acquireBodyScrollLock } from "./browser";
import { CARD_STATUS_META } from "./domain";
import type { DomainId } from "./navigation";
import type { ModuleSearchResponse, ProjectSummary, Snapshot } from "./schema";

interface CommandPaletteProps {
  open: boolean;
  theme: "dark" | "light";
  projects: ProjectSummary[];
  snapshot: Snapshot | null;
  onClose: () => void;
  onToggleTheme: () => void;
  onNavigateDomain: (domain: DomainId) => void;
  onSelectProject: (projectId: string) => void;
  onOpenCard: (cardCode: string) => void;
  onOpenLeanModule: (path: string) => void;
  onOpenCollaborate: () => void;
}

interface PaletteItem {
  id: string;
  group: string;
  label: string;
  meta?: string;
  dotStatus?: string;
  run: () => void;
}

export function CommandPalette({
  open,
  theme,
  projects,
  snapshot,
  onClose,
  onToggleTheme,
  onNavigateDomain,
  onSelectProject,
  onOpenCard,
  onOpenLeanModule,
  onOpenCollaborate,
}: CommandPaletteProps) {
  const [query, setQuery] = useState("");
  const [activeIdx, setActiveIdx] = useState(0);
  const [serverModuleIds, setServerModuleIds] = useState<string[]>([]);
  const inputRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setActiveIdx(0);
    setServerModuleIds([]);
    const release = acquireBodyScrollLock();
    const t = window.setTimeout(() => inputRef.current?.focus(), 20);
    return () => {
      release();
      window.clearTimeout(t);
    };
  }, [open]);

  const hasModules = (snapshot?.modules?.length ?? 0) > 0;

  useEffect(() => {
    const q = query.trim();
    const pid = snapshot?.project.id;
    if (!open || q.length < 2 || !pid || !hasModules) {
      setServerModuleIds([]);
      return;
    }
    const timer = window.setTimeout(async () => {
      try {
        const res = await apiFetch<ModuleSearchResponse>(
          `/api/module-search?projectId=${encodeURIComponent(pid)}&q=${encodeURIComponent(q)}`,
        );
        setServerModuleIds(res.ids || []);
      } catch {
        setServerModuleIds([]);
      }
    }, 200);
    return () => window.clearTimeout(timer);
  }, [open, query, snapshot?.project.id, hasModules]);

  const items = useMemo<PaletteItem[]>(() => {
    const q = query.trim().toLowerCase();
    const out: PaletteItem[] = [];

    // 1. Projects
    for (const p of projects) {
      if (!q || p.slug.toLowerCase().includes(q) || p.title.toLowerCase().includes(q)) {
        out.push({
          id: `proj:${p.id}`,
          group: "项目星系",
          label: `${p.slug} · ${p.title}`,
          meta: `${p.completedCards}/${p.totalCards} 卡 · ${p.codeStats.leanCodeLines.toLocaleString()} 行`,
          run: () => {
            onSelectProject(p.id);
            onClose();
          },
        });
      }
    }

    // 2. Cards in current project
    const cards = (snapshot?.nodes || [])
      .filter(
        n =>
          !q ||
          n.id.toLowerCase().includes(q) ||
          n.title.toLowerCase().includes(q),
      )
      .slice(0, q ? 12 : 6);
    for (const c of cards) {
      out.push({
        id: `card:${c.id}`,
        group: `任务卡 · ${snapshot?.project.slug || ""}`,
        label: `${c.id} · ${c.title}`,
        meta: CARD_STATUS_META[c.status]?.label || c.status,
        dotStatus: c.status,
        run: () => {
          onOpenCard(c.id);
          onClose();
        },
      });
    }

    // 3. Lean modules & declaration search matches
    const serverSet = new Set(serverModuleIds);
    const mods = (snapshot?.modules || [])
      .filter(
        m =>
          !q ||
          serverSet.has(m.id) ||
          m.id.toLowerCase().includes(q) ||
          m.path.toLowerCase().includes(q),
      )
      .slice(0, q ? 10 : 5);
    for (const m of mods) {
      out.push({
        id: `mod:${m.id}`,
        group: "Lean 模块与声明",
        label: m.id,
        meta: `${m.declarationCount} 声明 · ${m.path}`,
        run: () => {
          onOpenLeanModule(m.path);
          onClose();
        },
      });
    }

    // 4. Quick actions
    const actions: PaletteItem[] = [
      {
        id: "act:theme",
        group: "快捷操作",
        label: theme === "dark" ? "切换到白昼阅读模式 (Editorial Light)" : "切换到纯黑曜石深色模式 (Obsidian Dark)",
        run: () => { onToggleTheme(); onClose(); },
      },
      {
        id: "act:cosmos",
        group: "快捷操作",
        label: "前往 宇宙 (3D 星系与项目视图)",
        run: () => { onNavigateDomain("cosmos"); onClose(); },
      },
      {
        id: "act:mission",
        group: "快捷操作",
        label: "前往 运行台 (实时作业与全宽流式日志)",
        run: () => { onNavigateDomain("mission"); onClose(); },
      },
      {
        id: "act:grid",
        group: "快捷操作",
        label: "前往 算力网 (四维曲线与统一槽位矩阵)",
        run: () => { onNavigateDomain("grid"); onClose(); },
      },
      {
        id: "act:people",
        group: "快捷操作",
        label: "前往 荣誉榜 (协作者完成统计)",
        run: () => { onNavigateDomain("people"); onClose(); },
      },
      {
        id: "act:gov",
        group: "快捷操作",
        label: "前往 治理中心 (项目配置 / 终极审批 / 权限)",
        run: () => { onNavigateDomain("governance"); onClose(); },
      },
      {
        id: "act:collab",
        group: "快捷操作",
        label: "打开 参与协作 (下载工作区 / 算力节点 ZIP)",
        run: () => { onOpenCollaborate(); onClose(); },
      },
    ];
    for (const a of actions) {
      if (!q || a.label.toLowerCase().includes(q)) out.push(a);
    }
    return out;
  }, [
    query,
    projects,
    snapshot,
    serverModuleIds,
    theme,
    onClose,
    onToggleTheme,
    onNavigateDomain,
    onSelectProject,
    onOpenCard,
    onOpenLeanModule,
    onOpenCollaborate,
  ]);

  useEffect(() => {
    setActiveIdx(0);
  }, [query]);

  if (!open) return null;

  const grouped: { group: string; items: { item: PaletteItem; flatIndex: number }[] }[] = [];
  items.forEach((item, flatIndex) => {
    let bucket = grouped.find(g => g.group === item.group);
    if (!bucket) {
      bucket = { group: item.group, items: [] };
      grouped.push(bucket);
    }
    bucket.items.push({ item, flatIndex });
  });

  const iconFor = (id: string) => {
    if (id.startsWith("proj:") || id === "act:cosmos") return <Orbit size={14} />;
    if (id.startsWith("mod:")) return <Code2 size={14} />;
    if (id === "act:mission") return <Activity size={14} />;
    if (id === "act:grid") return <Cpu size={14} />;
    if (id === "act:people") return <Users size={14} />;
    if (id === "act:gov") return <Shield size={14} />;
    if (id === "act:collab") return <Download size={14} />;
    if (id === "act:theme") return theme === "dark" ? <Sun size={14} /> : <Moon size={14} />;
    return null;
  };

  return (
    <div
      className="cmdk-backdrop"
      role="dialog"
      aria-modal="true"
      aria-label="全局命令与检索面板"
      onClick={e => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        className="cmdk-modal"
        onKeyDown={e => {
          if (e.key === "Escape") {
            e.preventDefault();
            onClose();
          } else if (e.key === "ArrowDown") {
            e.preventDefault();
            setActiveIdx(i => (items.length ? (i + 1) % items.length : 0));
          } else if (e.key === "ArrowUp") {
            e.preventDefault();
            setActiveIdx(i => (items.length ? (i - 1 + items.length) % items.length : 0));
          } else if (e.key === "Enter" && items[activeIdx]) {
            e.preventDefault();
            items[activeIdx].run();
          }
        }}
      >
        <div className="cmdk-input-row">
          <Search size={16} style={{ color: "var(--text-3)" }} />
          <input
            ref={inputRef}
            value={query}
            onChange={e => setQuery(e.target.value)}
            placeholder="搜索项目星系、卡片代号、Lean 声明或快捷操作…"
          />
          <kbd
            className="cmdk-esc-kbd"
            style={{ fontSize: 11, padding: "2px 6px", borderRadius: 6, border: "1px solid var(--border-strong)", color: "var(--text-3)", flexShrink: 0 }}
          >
            ESC
          </kbd>
          <button
            type="button"
            className="icon-button cmdk-close-btn"
            onClick={onClose}
            aria-label="关闭检索面板"
            title="关闭 (ESC)"
          >
            <X size={15} />
          </button>
        </div>

        <div className="cmdk-list">
          {grouped.length === 0 ? (
            <div className="vl-loading" style={{ minHeight: 120 }}>没有匹配的结果。</div>
          ) : (
            grouped.map(g => (
              <div key={g.group}>
                <div className="cmdk-group-title">{g.group}</div>
                {g.items.map(({ item, flatIndex }) => (
                  <button
                    key={item.id}
                    type="button"
                    className={`cmdk-item ${flatIndex === activeIdx ? "active" : ""}`}
                    onMouseEnter={() => setActiveIdx(flatIndex)}
                    onClick={item.run}
                  >
                    <span style={{ display: "inline-flex", alignItems: "center", gap: 8, minWidth: 0 }}>
                      {item.dotStatus ? (
                        <span className={`vl-dot dot-${item.dotStatus}`} />
                      ) : (
                        <span style={{ color: "var(--text-3)", display: "inline-flex" }}>{iconFor(item.id)}</span>
                      )}
                      <span style={{ overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{item.label}</span>
                    </span>
                    {item.meta && (
                      <span className="mono" style={{ fontSize: 11.5, color: "var(--text-3)", flexShrink: 0 }}>
                        {item.meta}
                      </span>
                    )}
                  </button>
                ))}
              </div>
            ))
          )}
        </div>
      </div>
    </div>
  );
}
