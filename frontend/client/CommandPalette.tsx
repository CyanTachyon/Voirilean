import { useEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { Activity, Code2, Cpu, Loader2, Moon, Orbit, Search, Shield, Sun, User, Users, X } from "lucide-react";
import { apiFetch } from "./api";
import { CARD_STATUS_META } from "./domain";
import { matchesQuery } from "./format";
import { useBackdropDismiss, useDialogEscapeAndScrollLock, useMediaQuery } from "./hooks";
import type { DomainId } from "./navigation";
import type { ModuleSearchResponse, ProjectSummary, Snapshot } from "./schema";

interface CommandPaletteProps {
  open: boolean;
  theme: "dark" | "light";
  inProjectView?: boolean;
  loadingModules?: boolean;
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
  fullLabel?: string;
  meta?: string;
  dotStatus?: string;
  icon?: ReactNode;
  run: () => void;
}

const DOMAIN_NAV_ACTIONS: readonly { id: DomainId; label: string; icon: ReactNode }[] = [
  { id: "cosmos", label: "前往 宇宙 (3D 星系与项目视图)", icon: <Orbit size={14} /> },
  { id: "mission", label: "前往 运行台 (实时作业与全宽流式日志)", icon: <Activity size={14} /> },
  { id: "grid", label: "前往 算力网 (四维曲线与统一槽位矩阵)", icon: <Cpu size={14} /> },
  { id: "people", label: "前往 荣誉榜 (协作者完成统计)", icon: <Users size={14} /> },
  { id: "governance", label: "前往 治理中心 (项目配置 / 终极审批 / 权限)", icon: <Shield size={14} /> },
];

export function CommandPalette({
  open,
  theme,
  inProjectView = true,
  loadingModules = false,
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
  const [searchingModules, setSearchingModules] = useState(false);
  const inputRef = useRef<HTMLInputElement | null>(null);
  const isMobile = useMediaQuery("(max-width: 768px)");

  useDialogEscapeAndScrollLock(open, onClose);
  const backdropProps = useBackdropDismiss(onClose);

  useEffect(() => {
    if (!open) return;
    setQuery("");
    setActiveIdx(0);
    setServerModuleIds([]);
    setSearchingModules(false);
    const t = window.setTimeout(() => inputRef.current?.focus(), 20);
    return () => window.clearTimeout(t);
  }, [open]);

  const searchSeqRef = useRef(0);
  useEffect(() => {
    const q = query.trim();
    const pid = snapshot?.project.id;
    const seq = ++searchSeqRef.current;
    if (!open || q.length < 2 || !pid) {
      setServerModuleIds([]);
      setSearchingModules(false);
      return;
    }
    setSearchingModules(true);
    const timer = window.setTimeout(async () => {
      if (searchSeqRef.current !== seq) return;
      try {
        const res = await apiFetch<ModuleSearchResponse>(
          `/api/module-search?projectId=${encodeURIComponent(pid)}&q=${encodeURIComponent(q)}`,
        );
        if (searchSeqRef.current === seq) setServerModuleIds(res.ids || []);
      } catch {
        if (searchSeqRef.current === seq) setServerModuleIds([]);
      } finally {
        if (searchSeqRef.current === seq) setSearchingModules(false);
      }
    }, 180);
    return () => {
      window.clearTimeout(timer);
      searchSeqRef.current++;
    };
  }, [open, query, snapshot?.project.id]);

  const items = useMemo<PaletteItem[]>(() => {
    const q = query.trim().toLowerCase();
    const out: PaletteItem[] = [];
    const runAndClose = (fn: () => void) => () => { fn(); onClose(); };

    for (const p of (q ? projects.filter(pr => matchesQuery(q, pr.id, pr.title)) : projects.slice(0, 3))) {
      out.push({
        id: `proj:${p.id}`,
        group: "项目星系",
        label: `${p.id} · ${p.title}`,
        meta: `${p.completedCards.toLocaleString()}/${p.totalCards.toLocaleString()} 卡 · 净代码 ${p.codeStats.leanCodeLines.toLocaleString()} 行`,
        icon: <Orbit size={14} />,
        run: runAndClose(() => onSelectProject(p.id)),
      });
    }

    for (const c of (snapshot?.nodes || []).filter(n => matchesQuery(q, n.id, n.title)).slice(0, q ? 12 : 3)) {
      out.push({
        id: `card:${c.id}`,
        group: `任务卡 · ${snapshot?.project.id || ""}`,
        label: `${c.id} · ${c.title}`,
        meta: CARD_STATUS_META[c.status]?.label || c.status,
        dotStatus: c.status,
        run: runAndClose(() => onOpenCard(c.id)),
      });
    }

    const modGroup = "Lean 模块与声明";
    const modById = new Map((snapshot?.modules || []).map(m => [m.id, m]));
    const modLimit = q ? 12 : 2;
    const seenModIds = new Set<string>();
    const pushModItem = (id: string, isServerMatch: boolean) => {
      if (seenModIds.has(id) || seenModIds.size >= modLimit) return;
      seenModIds.add(id);
      const m = modById.get(id);
      const cleanId = id.replace(/^src\./, "");
      if (m) {
        const segs = m.path.split("/");
        const dirTag = segs.length > 2 ? segs[segs.length - 2]! : segs[0] || "";
        out.push({
          id: `mod:${m.id}`,
          group: modGroup,
          label: cleanId,
          fullLabel: m.id,
          meta: m.declarationCount > 0
            ? (dirTag ? `${dirTag} · ${m.declarationCount.toLocaleString()} 声明` : `${m.declarationCount.toLocaleString()} 声明`)
            : dirTag,
          icon: <Code2 size={14} />,
          run: runAndClose(() => onOpenLeanModule(m.path)),
        });
      } else {
        const parts = cleanId.split(".");
        const dirTag = parts.length > 2 ? parts[parts.length - 2]! : "";
        out.push({
          id: `mod:${id}`,
          group: modGroup,
          label: cleanId,
          fullLabel: id,
          meta: isServerMatch ? (dirTag ? `${dirTag} · 声明匹配` : "声明匹配") : dirTag,
          icon: <Code2 size={14} />,
          run: runAndClose(() => onOpenLeanModule(id)),
        });
      }
    };
    if (q) {
      for (const id of serverModuleIds) pushModItem(id, true);
    }
    for (const m of (snapshot?.modules || [])) {
      if (seenModIds.size >= modLimit) break;
      if (!q || matchesQuery(q, m.id, m.path)) pushModItem(m.id, false);
    }

    const actions: PaletteItem[] = [
      {
        id: "act:collab",
        group: "快捷操作",
        label: "打开 个人中心 (工作区 / 算力节点 / MCP / 托管 Agent)",
        icon: <User size={14} />,
        run: runAndClose(onOpenCollaborate),
      },
      {
        id: "act:theme",
        group: "快捷操作",
        label: theme === "dark" ? "切换到白昼阅读模式 (Editorial Light)" : "切换到纯黑曜石深色模式 (Obsidian Dark)",
        icon: theme === "dark" ? <Sun size={14} /> : <Moon size={14} />,
        run: runAndClose(onToggleTheme),
      },
      ...DOMAIN_NAV_ACTIONS.map(a => ({
        id: `act:${a.id}`,
        group: "快捷操作",
        label: a.label,
        icon: a.icon,
        run: runAndClose(() => onNavigateDomain(a.id)),
      })),
    ];
    for (const a of actions) if (matchesQuery(q, a.label)) out.push(a);
    return out;
  }, [query, projects, snapshot, serverModuleIds, searchingModules, theme, onClose, onToggleTheme, onNavigateDomain, onSelectProject, onOpenCard, onOpenLeanModule, onOpenCollaborate]);

  useEffect(() => { setActiveIdx(0); }, [query]);
  if (!open) return null;

  const searchingAny = searchingModules || (Boolean(query.trim()) && loadingModules);
  const grouped = new Map<string, { item: PaletteItem; flatIndex: number }[]>();
  items.forEach((item, flatIndex) => {
    const bucket = grouped.get(item.group) || [];
    bucket.push({ item, flatIndex });
    grouped.set(item.group, bucket);
  });

  return (
    <div className="cmdk-backdrop" role="dialog" aria-modal="true" aria-label="全局命令与检索面板" {...backdropProps}>
      <div
        className="cmdk-modal"
        onKeyDown={e => {
          if (e.key === "ArrowDown") { e.preventDefault(); setActiveIdx(i => (items.length ? (i + 1) % items.length : 0)); }
          else if (e.key === "ArrowUp") { e.preventDefault(); setActiveIdx(i => (items.length ? (i - 1 + items.length) % items.length : 0)); }
          else if (e.key === "Enter" && items[activeIdx]) { e.preventDefault(); items[activeIdx].run(); }
        }}
      >
        <div className="cmdk-input-row">
          <Search size={16} style={{ color: "var(--text-3)" }} />
          <input
            ref={inputRef}
            value={query}
            onChange={e => setQuery(e.target.value)}
            placeholder={isMobile ? "搜索项目、卡片或模块…" : "搜索项目星系、卡片代号、Lean 模块或声明、快捷操作…"}
          />
          <button type="button" className="icon-button cmdk-close-btn" onClick={onClose} aria-label="关闭检索面板" title="关闭 (ESC)"><X size={15} /></button>
        </div>

        {snapshot?.project && (
          <div className="cmdk-scope-bar">
            <span>
              卡片与 Lean 作用域：<strong style={{ color: "var(--text-2)" }}>{snapshot.project.title}</strong>
            </span>
            {!inProjectView && <span className="mono">输入项目名可切换</span>}
          </div>
        )}

        <div className="cmdk-list">
          {grouped.size === 0 ? (
            searchingAny ? (
              <div className="vl-loading" style={{ minHeight: 120, gap: 8 }} role="status">
                <Loader2 size={14} className="vl-spin" /> 正在跨模块检索 Lean 模块与声明…
              </div>
            ) : (
              <div className="vl-loading" style={{ minHeight: 120 }}>没有匹配的结果。</div>
            )
          ) : (
            <>
              {[...grouped.entries()].map(([group, entries]) => (
                <div key={group}>
                  <div className="cmdk-group-title">{group}</div>
                  {entries.map(({ item, flatIndex }) => (
                    <button
                      key={item.id}
                      type="button"
                      className={`cmdk-item ${flatIndex === activeIdx ? "active" : ""}`}
                      onMouseEnter={() => setActiveIdx(flatIndex)}
                      onClick={item.run}
                    >
                      <span className="cmdk-item-main">
                        {item.dotStatus ? <span className={`vl-dot dot-${item.dotStatus}`} /> : <span style={{ color: "var(--text-3)", display: "inline-flex", flexShrink: 0 }}>{item.icon}</span>}
                        <span className="cmdk-item-label" title={item.fullLabel || item.label}>{item.label}</span>
                      </span>
                      {item.meta && <span className="cmdk-item-meta mono" title={item.meta}>{item.meta}</span>}
                    </button>
                  ))}
                </div>
              ))}
              {searchingAny && !items.some(i => i.id.startsWith("mod:")) && (
                <div className="cmdk-searching-row" role="status">
                  <Loader2 size={12} className="vl-spin" /> 正在跨模块检索 Lean 模块与声明…
                </div>
              )}
            </>
          )}
        </div>
        <div className="cmdk-footer mono" aria-hidden="true">
          <span>↑↓ 选择</span>
          <span>↵ 打开</span>
          <span>ESC 关闭</span>
        </div>
      </div>
    </div>
  );
}
