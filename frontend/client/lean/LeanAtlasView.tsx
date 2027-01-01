import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { SearchInput } from "../FormControls";
import { useDebouncedModuleSearch } from "../hooks";
import type { LeanViewMode } from "../navigation";
import type { Snapshot } from "../schema";
import type { ThemeMode } from "../spatial/SpatialSceneAdapter";
import { useModuleDetails } from "../useSnapshot";
import { LeanConstellation3D } from "./LeanConstellation3D";
import { LeanSpectralGraph2D } from "./LeanSpectralGraph2D";
import { LeanTreemapView } from "./LeanTreemapView";
import "./leanAtlas.css";

interface LeanAtlasViewProps {
  snapshot: Snapshot | null;
  loading?: boolean;
  theme: ThemeMode;
  mode: LeanViewMode;
  suspended?: boolean;
  onChangeMode: (mode: LeanViewMode) => void;
  onOpenFile: (path: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
  onOpenOverview?: () => void;
  onOpenDocs?: () => void;
}

export function LeanAtlasView({
  snapshot,
  loading = false,
  theme,
  mode,
  suspended = false,
  onChangeMode,
  onOpenFile,
  onOpenCardDossier,
  onOpenOverview,
  onOpenDocs,
}: LeanAtlasViewProps) {
  const modules = snapshot?.modules || [];
  const modulesRef = useRef(modules);
  modulesRef.current = modules;
  const projectId = snapshot?.project.id || "";

  const [selectedModId, setSelectedModId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");

  const handleSearchChange = useCallback((v: string) => setSearchQuery(v), []);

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

  useEffect(() => {
    setSearchQuery("");
    setSelectedModId(null);
  }, [projectId]);

  const { ids: serverMatchedIds, loading: searchLoading } = useDebouncedModuleSearch(
    projectId, searchQuery, { debounceMs: 220, minLength: 1 },
  );
  const searchMatchedIds = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q || !projectId) return null;
    const combined = new Set<string>(serverMatchedIds);
    for (const m of modules) {
      if (m.id.toLowerCase().includes(q) || m.path.toLowerCase().includes(q)) combined.add(m.id);
    }
    return combined;
  }, [searchQuery, projectId, modules, serverMatchedIds]);

  const openModuleFile = useCallback(
    (modId: string, line?: number) => {
      const mod = modulesRef.current.find(m => m.id === modId);
      onOpenFile(mod ? mod.path : modId, line);
    },
    [onOpenFile],
  );

  const totalDecls = useMemo(() => modules.reduce((s, m) => s + m.declarationCount, 0), [modules]);

  // MODE 1: Full-Viewport 100dvh 3D Phyllotaxis Proof Bloom (mounted strictly on demand)
  if (mode === "constellation") {
    return (
      <LeanConstellation3D
        projectId={projectId}
        projectTitle={snapshot?.project.title || projectId}
        theme={theme}
        modules={modules}
        loading={loading}
        totalDecls={totalDecls}
        selectedModId={selectedModId}
        detailedSelected={detailedSelected}
        loadingDecls={loadingDecls}
        suspended={suspended}
        onSelectModId={setSelectedModId}
        onOpenReader={openModuleFile}
        onOpenCardDossier={onOpenCardDossier}
        onOpenOverview={onOpenOverview}
        onOpenDocs={onOpenDocs}
        onSwitchTo2D={() => onChangeMode("spectral")}
      />
    );
  }

  return (
    <section
      className={`vl-main-workspace full-bleed has-mode-rail vlm-page la-workspace${mode === "spectral" ? " is-dag-view" : ""}`}
      aria-label="Lean 代码光谱图谱"
    >
      <div className="vlm-masthead-top la-masthead">
        <div className="vlm-row la-masthead-left">
          <h1 className="vlm-masthead-title">{mode === "spectral" ? "2D 模块依赖图谱" : "模块分布与密度索引"}</h1>
          <span className="vlm-masthead-sep la-masthead-sep" aria-hidden="true" />
          <span className="vlm-masthead-meta la-masthead-meta mono">
            <span className="la-masthead-context">Lean 形式化图谱 ·</span>
            {modules.length === 0 && loading ? (
              "正在加载…"
            ) : (
              <>
                {searchMatchedIds !== null
                  ? (searchLoading
                    ? `检索中… ${searchMatchedIds.size.toLocaleString()}+`
                    : <>匹配 <b>{searchMatchedIds.size.toLocaleString()}</b> / {modules.length.toLocaleString()} 模块</>)
                  : <><b>{modules.length.toLocaleString()}</b> 模块</>}{" "}
                · <span style={{ whiteSpace: "nowrap" }}><b>{totalDecls.toLocaleString()}</b> 声明</span>
              </>
            )}
          </span>
        </div>

        <div className="vlm-row vlm-shrink-0 la-masthead-right">
          <div className="la-search-wrap">
            <SearchInput
              value={searchQuery}
              onChange={handleSearchChange}
              clearable
              placeholder="检索模块或 Lean 声明…"
              style={{ width: "100%" }}
            />
          </div>
        </div>
      </div>

      {mode === "spectral" && (
        <LeanSpectralGraph2D
          projectId={projectId}
          theme={theme}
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
          theme={theme}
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
