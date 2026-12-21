import { useCallback, useEffect, useMemo, useState } from "react";
import { apiFetch } from "../api";
import { SearchInput } from "../FormControls";
import type { LeanViewMode } from "../navigation";
import type { ModuleSearchResponse, Snapshot } from "../schema";
import { useModuleDetails } from "../useSnapshot";
import { LeanConstellation3D } from "./LeanConstellation3D";
import { LeanSourceReader } from "./LeanSourceReader";
import { LeanSpectralGraph2D } from "./LeanSpectralGraph2D";
import { LeanTreemapView } from "./LeanTreemapView";

interface LeanAtlasViewProps {
  snapshot: Snapshot | null;
  loading?: boolean;
  mode: LeanViewMode;
  initialDocPath?: string | null;
  initialLine?: number | null;
  onChangeMode: (mode: LeanViewMode) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanAtlasView({
  snapshot,
  loading = false,
  mode,
  initialDocPath,
  initialLine,
  onChangeMode,
  onOpenCardDossier,
}: LeanAtlasViewProps) {
  const modules = snapshot?.modules || [];
  const projectId = snapshot?.project.id || "";

  const [selectedModId, setSelectedModId] = useState<string | null>(null);
  const [searchQuery, setSearchQuery] = useState("");
  const [searchMatchedIds, setSearchMatchedIds] = useState<Set<string> | null>(null);
  const [targetLine, setTargetLine] = useState<number | undefined>(initialLine || undefined);

  // Sync initialDocPath (e.g. jump from 3D Preview, Card Dossier, or ⌘K)
  useEffect(() => {
    if (!initialDocPath || !modules.length) return;
    const found = modules.find(m => m.path === initialDocPath || m.id === initialDocPath);
    if (found) {
      setSelectedModId(found.id);
      if (initialLine) setTargetLine(initialLine);
    }
  }, [initialDocPath, initialLine, modules]);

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

  // Server-assisted Lean declaration search (/api/module-search)
  useEffect(() => {
    const q = searchQuery.trim();
    if (!q || !projectId) {
      setSearchMatchedIds(null);
      return;
    }
    const timer = window.setTimeout(async () => {
      try {
        const res = await apiFetch<ModuleSearchResponse>(
          `/api/module-search?projectId=${encodeURIComponent(projectId)}&q=${encodeURIComponent(q)}`,
        );
        const low = q.toLowerCase();
        const combined = new Set(res.ids || []);
        for (const m of modules) {
          if (m.id.toLowerCase().includes(low) || m.path.toLowerCase().includes(low)) {
            combined.add(m.id);
          }
        }
        setSearchMatchedIds(combined);
      } catch {
        const low = q.toLowerCase();
        setSearchMatchedIds(
          new Set(
            modules
              .filter(m => m.id.toLowerCase().includes(low) || m.path.toLowerCase().includes(low))
              .map(m => m.id),
          ),
        );
      }
    }, 240);
    return () => window.clearTimeout(timer);
  }, [searchQuery, projectId, modules]);

  const openModuleReader = useCallback(
    (modId: string, line?: number) => {
      setSelectedModId(modId);
      setTargetLine(line);
      onChangeMode("reader");
    },
    [onChangeMode],
  );

  const totalDecls = useMemo(() => modules.reduce((s, m) => s + m.declarationCount, 0), [modules]);

  // MODE 1: Full-Viewport 100dvh 3D Proof Constellation (mounted strictly on demand)
  if (mode === "constellation") {
    return (
      <LeanConstellation3D
        projectId={projectId}
        modules={modules}
        loading={loading}
        totalDecls={totalDecls}
        searchQuery={searchQuery}
        onSearchChange={setSearchQuery}
        searchMatchedIds={searchMatchedIds}
        selectedModId={selectedModId}
        detailedSelected={detailedSelected}
        loadingDecls={loadingDecls}
        onSelectModId={setSelectedModId}
        onOpenReader={openModuleReader}
        onOpenCardDossier={onOpenCardDossier}
      />
    );
  }

  return (
    <section className="vl-main-workspace full-bleed has-project-dock" aria-label="Lean 代码光谱图谱">
      <div className="vl-subview-header">
        <div className="vl-subview-title">
          <div className="eyebrow">
            LEAN SPECTRAL ATLAS · {modules.length} MODULES · {totalDecls} DECLARATIONS
          </div>
          <h1>
            {mode === "spectral"
              ? "2D 模块依赖图谱"
              : mode === "treemap"
                ? "代码分形热力图"
                : "数学笔记与 Lean 双栏对照阅读"}
          </h1>
        </div>

        <SearchInput
          value={searchQuery}
          onChange={setSearchQuery}
          placeholder="检索模块或 Lean 声明…"
          style={{ minWidth: 210, maxWidth: "100%" }}
        />
      </div>

      {mode === "spectral" && (
        <LeanSpectralGraph2D
          projectId={projectId}
          modules={modules}
          loading={loading}
          searchMatchedIds={searchMatchedIds}
          selectedModId={selectedModId}
          detailedSelected={detailedSelected}
          loadingDecls={loadingDecls}
          onSelectModId={setSelectedModId}
          onOpenReader={openModuleReader}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}

      {mode === "treemap" && (
        <LeanTreemapView
          modules={modules}
          searchMatchedIds={searchMatchedIds}
          onOpenReader={openModuleReader}
        />
      )}

      {mode === "reader" && (
        <LeanSourceReader
          projectId={projectId}
          modules={modules}
          searchMatchedIds={searchMatchedIds}
          selectedMod={selectedMod}
          detailedSelected={detailedSelected}
          targetLine={targetLine}
          onSelectModId={setSelectedModId}
          onTargetLineChange={setTargetLine}
          onOpenReader={openModuleReader}
          onOpenCardDossier={onOpenCardDossier}
        />
      )}
    </section>
  );
}
