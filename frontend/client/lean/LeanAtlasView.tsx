import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { apiFetch } from "../api";
import { SearchInput } from "../FormControls";
import { useMediaQuery } from "../hooks";
import type { LeanViewMode } from "../navigation";
import type { ModuleSearchResponse, Snapshot } from "../schema";
import { useModuleDetails } from "../useSnapshot";
import { LeanConstellation3D } from "./LeanConstellation3D";
import { LeanSpectralGraph2D } from "./LeanSpectralGraph2D";
import { LeanTreemapView } from "./LeanTreemapView";

interface LeanAtlasViewProps {
  snapshot: Snapshot | null;
  loading?: boolean;
  mode: LeanViewMode;
  onChangeMode: (mode: LeanViewMode) => void;
  onOpenFile: (path: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanAtlasView({
  snapshot,
  loading = false,
  mode,
  onChangeMode,
  onOpenFile,
  onOpenCardDossier,
}: LeanAtlasViewProps) {
  const modules = snapshot?.modules || [];
  const modulesRef = useRef(modules);
  modulesRef.current = modules;
  const projectId = snapshot?.project.id || "";

  const [selectedModId, setSelectedModId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchMatchedIds, setSearchMatchedIds] = useState<Set<string> | null>(null);
  const [searchLoading, setSearchLoading] = useState(false);
  const isCompact = useMediaQuery("(max-width: 768px)");

  const handleSearchChange = useCallback((v: string) => {
    setSearchQuery(v);
    if (!v.trim()) {
      setSearchMatchedIds(null);
      setSearchLoading(false);
    }
  }, []);

  const selectedMod = useMemo(
    () => modules.find(m => m.id === selectedModId) || null,
    [modules, selectedModId],
  );
  const { modules: detailedModules, loading: loadingDecls } = useModuleDetails(
    snapshot,
    selectedMod || undefined,
  );
  const detailedSelected = useMemo(
    () => detailedModules.find(m => m.id === selectedModId) || selectedMod,
    [detailedModules, selectedModId, selectedMod],
  );

  // Reset search state cleanly when switching projects
  useEffect(() => {
    setSearchQuery("");
    setSearchMatchedIds(null);
    setSearchLoading(false);
  }, [projectId]);

  // Instant local id/path match + debounced server-assisted Lean declaration search (/api/module-search)
  const hasModules = modules.length > 0;
  const searchSeqRef = useRef(0);
  useEffect(() => {
    const q = searchQuery.trim();
    const seq = ++searchSeqRef.current;
    if (!q || !projectId) {
      setSearchMatchedIds(null);
      setSearchLoading(false);
      return;
    }
    const low = q.toLowerCase();
    const localIds = new Set(
      modulesRef.current.filter(m => m.id.toLowerCase().includes(low) || m.path.toLowerCase().includes(low)).map(m => m.id),
    );
    setSearchMatchedIds(localIds);
    setSearchLoading(true);
    const timer = window.setTimeout(async () => {
      if (searchSeqRef.current !== seq) return;
      const combined = new Set(localIds);
      try {
        const res = await apiFetch<ModuleSearchResponse>(
          `/api/module-search?projectId=${encodeURIComponent(projectId)}&q=${encodeURIComponent(q)}`,
        );
        if (searchSeqRef.current !== seq) return;
        for (const id of res.ids || []) combined.add(id);
      } catch {
        if (searchSeqRef.current !== seq) return;
      } finally {
        if (searchSeqRef.current === seq) {
          setSearchMatchedIds(combined);
          setSearchLoading(false);
        }
      }
    }, 220);
    return () => {
      window.clearTimeout(timer);
      searchSeqRef.current++;
    };
  }, [searchQuery, projectId, hasModules]);

  const openModuleFile = useCallback(
    (modId: string, line?: number) => {
      const mod = modulesRef.current.find(m => m.id === modId);
      onOpenFile(mod ? mod.path : modId, line);
    },
    [onOpenFile],
  );

  const totalDecls = useMemo(() => modules.reduce((s, m) => s + m.declarationCount, 0), [modules]);

  // MODE 1: Full-Viewport 100dvh 3D Proof Constellation (mounted strictly on demand)
  if (mode === "constellation") {
    return (
      <LeanConstellation3D
        projectId={projectId}
        projectTitle={snapshot?.project.title || projectId}
        modules={modules}
        loading={loading}
        totalDecls={totalDecls}
        selectedModId={selectedModId}
        detailedSelected={detailedSelected}
        loadingDecls={loadingDecls}
        onSelectModId={setSelectedModId}
        onOpenReader={openModuleFile}
        onOpenCardDossier={onOpenCardDossier}
      />
    );
  }

  return (
    <section className={`vl-main-workspace full-bleed has-mode-rail${mode === "spectral" ? " is-dag-view" : ""}`} aria-label="Lean 代码光谱图谱">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            Lean 形式化图谱 ·{" "}
            {modules.length === 0 && loading ? (
              "正在加载模块索引…"
            ) : (
              <>
                {searchMatchedIds !== null
                  ? (searchLoading
                    ? `检索声明中…（已匹配 ${searchMatchedIds.size.toLocaleString()}+ 模块）`
                    : `匹配 ${searchMatchedIds.size.toLocaleString()} / ${modules.length.toLocaleString()} 模块`)
                  : `${modules.length.toLocaleString()} 模块`}{" "}
                · <span style={{ whiteSpace: "nowrap" }}>{totalDecls.toLocaleString()} 声明</span>
              </>
            )}
          </div>
          <h1>{mode === "spectral" ? "2D 模块依赖图谱" : "模块分布与密度索引"}</h1>
        </div>

        <SearchInput
          value={searchQuery}
          onChange={handleSearchChange}
          clearable
          placeholder="检索模块或 Lean 声明…"
          style={{ flex: isCompact ? "1 1 100%" : "0 1 240px", minWidth: isCompact ? 0 : 210, maxWidth: "100%" }}
        />
      </div>

      {mode === "spectral" && (
        <LeanSpectralGraph2D
          projectId={projectId}
          modules={modules}
          loading={loading}
          searchQuery={searchQuery}
          searchMatchedIds={searchMatchedIds}
          selectedModId={selectedModId}
          detailedSelected={detailedSelected}
          loadingDecls={loadingDecls}
          onSelectModId={setSelectedModId}
          onClearSearch={() => handleSearchChange("")}
          onOpenReader={openModuleFile}
          onSwitchTreemap={() => onChangeMode("treemap")}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}

      {mode === "treemap" && (
        <LeanTreemapView
          modules={modules}
          loading={loading}
          searchQuery={searchQuery}
          searchMatchedIds={searchMatchedIds}
          onClearSearch={() => handleSearchChange("")}
          onOpenReader={openModuleFile}
        />
      )}
    </section>
  );
}
