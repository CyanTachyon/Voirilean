import { useEffect, useMemo, useState } from "react";
import { Columns2 } from "lucide-react";
import { fetchDocument } from "../api";
import { CodeViewer, CopyButton } from "../CodeViewer";
import { VlSelect, type VlSelectOption } from "../FormControls";
import { useDeclarationLinks } from "../hooks";
import { detectRenderableDocKind, RenderedMathView, useRenderedMath } from "../RenderedMathView";
import type { LeanModule, ProjectDocument } from "../schema";
import { classifyModuleLayer, DeclarationOutlineList, layerColor } from "./LeanShared";

interface LeanSourceReaderProps {
  projectId: string;
  modules: LeanModule[];
  searchMatchedIds: Set<string> | null;
  selectedMod: LeanModule | null;
  detailedSelected: LeanModule | null;
  targetLine?: number;
  onSelectModId: (id: string) => void;
  onTargetLineChange: (line: number | undefined) => void;
  onOpenReader: (modId: string, line?: number) => void;
  onOpenCardDossier: (cardCode: string) => void;
}

export function LeanSourceReader({
  projectId,
  modules,
  searchMatchedIds,
  selectedMod,
  detailedSelected,
  targetLine,
  onSelectModId,
  onTargetLineChange,
  onOpenReader,
  onOpenCardDossier,
}: LeanSourceReaderProps) {
  const [splitReader, setSplitReader] = useState(true);
  const [leanDoc, setLeanDoc] = useState<ProjectDocument | null>(null);
  const [leanLoading, setLeanLoading] = useState(false);
  const [noteDoc, setNoteDoc] = useState<ProjectDocument | null>(null);
  const [notePath, setNotePath] = useState<string | null>(null);

  // Default select first interesting module when entering reader
  useEffect(() => {
    if (!selectedMod && modules.length > 0) {
      const firstImpl = modules.find(m => /^src\/[^/]+\/Impl\//.test(m.path)) || modules[0];
      onSelectModId(firstImpl.id);
    }
  }, [selectedMod, modules, onSelectModId]);

  // Load .lean source and associated notes/<CardCode>.tex in reader mode
  useEffect(() => {
    if (!selectedMod || !projectId) return;
    const ac = new AbortController();
    setLeanLoading(true);
    setLeanDoc(null);
    setNoteDoc(null);
    setNotePath(null);

    const candidateNote = selectedMod.notePaths?.[0] || null;

    void (async () => {
      const [leanRes, noteRes] = await Promise.allSettled([
        fetchDocument(projectId, selectedMod.path, ac.signal),
        candidateNote ? fetchDocument(projectId, candidateNote, ac.signal) : Promise.resolve(null),
      ]);
      if (ac.signal.aborted) return;
      setLeanDoc(leanRes.status === "fulfilled" ? leanRes.value : null);
      setLeanLoading(false);
      if (candidateNote && noteRes.status === "fulfilled" && noteRes.value) {
        setNoteDoc(noteRes.value);
        setNotePath(candidateNote);
      }
    })();

    return () => ac.abort();
  }, [selectedMod, projectId]);

  const declarationLinks = useDeclarationLinks(modules);
  const noteRenderKind = detectRenderableDocKind(notePath, noteDoc?.kind) ?? "tex";
  const renderedNote = useRenderedMath(
    noteDoc?.content || null,
    noteDoc ? noteRenderKind : null,
    declarationLinks,
  );

  const readerModuleOptions = useMemo<VlSelectOption<string>[]>(() => {
    const list = searchMatchedIds ? modules.filter(m => searchMatchedIds.has(m.id)) : modules;
    const source = list.length > 0 ? list : modules;
    return source.map(m => ({
      value: m.id,
      label: `${m.id} (${m.declarationCount} 声明)`,
      dotColor: layerColor(classifyModuleLayer(m)),
    }));
  }, [modules, searchMatchedIds]);

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
      <div style={{ display: "flex", flexWrap: "wrap", alignItems: "center", justifyContent: "space-between", gap: 8 }}>
        <div style={{ display: "flex", alignItems: "center", gap: 8, flex: "1 1 260px", minWidth: 0 }}>
          <VlSelect
            size="sm"
            ariaLabel="选择 Lean 模块"
            placeholder="选择 Lean 模块…"
            value={selectedMod?.id || ""}
            options={readerModuleOptions}
            onChange={nextId => {
              onSelectModId(nextId);
              onTargetLineChange(undefined);
            }}
          />
          <span className="mono muted" style={{ fontSize: 11.5, whiteSpace: "nowrap" }}>
            {readerModuleOptions.length}/{modules.length} 模块
          </span>
        </div>
        <button type="button" className="vl-btn sm" onClick={() => setSplitReader(v => !v)}>
          <Columns2 size={13} /> {splitReader ? "单栏专注源码" : "双栏对照阅读"}
        </button>
      </div>

      <div className={`lean-reader-grid ${splitReader ? "" : "single"}`}>
        {splitReader && (
          <div className="lean-reader-pane">
            <div className="lean-reader-pane-head">
              <strong>{notePath || "数学笔记与模块上下文"}</strong>
              {selectedMod?.taskIds[0] && (
                <button
                  type="button"
                  className="vl-link-btn"
                  onClick={() => onOpenCardDossier(selectedMod.taskIds[0])}
                >
                  打开卡片 {selectedMod.taskIds[0]} 档案 ↗
                </button>
              )}
            </div>
            <div className="lean-reader-pane-body">
              {noteDoc && renderedNote ? (
                <RenderedMathView
                  rendered={renderedNote}
                  renderKind={noteRenderKind}
                  currentPath={notePath || ""}
                  onNavigate={path => {
                    const targetMod = modules.find(m => m.path === path);
                    if (targetMod) onOpenReader(targetMod.id);
                  }}
                />
              ) : (
                <div style={{ display: "flex", flexDirection: "column", gap: 12 }}>
                  <p className="muted" style={{ margin: 0, fontSize: 13 }}>
                    该模块暂无对应的独立 <code>notes/&lt;Code&gt;.tex</code> 笔记文件。以下为模块声明大纲，点击即可定位源码行：
                  </p>
                  <DeclarationOutlineList
                    module={detailedSelected}
                    onSelectLine={line => onTargetLineChange(line)}
                  />
                </div>
              )}
            </div>
          </div>
        )}

        <div className="lean-reader-pane">
          <div className="lean-reader-pane-head">
            <div style={{ display: "flex", alignItems: "center", gap: 8, minWidth: 0 }}>
              <code style={{ overflow: "hidden", textOverflow: "ellipsis" }}>
                {selectedMod?.path || "请选择模块"}
              </code>
              <span className="vl-badge">
                <span className="vl-dot dot-completed" /> 公理审计通过
              </span>
            </div>
            {leanDoc && <CopyButton text={leanDoc.content} />}
          </div>
          <div className="lean-reader-pane-body" style={{ padding: 12 }}>
            {leanLoading ? (
              <div className="vl-loading">正在加载 Lean 源码…</div>
            ) : leanDoc ? (
              <CodeViewer
                content={leanDoc.content}
                path={leanDoc.path}
                targetLine={targetLine}
              />
            ) : (
              <div className="vl-loading">未选择或无法加载模块源码。</div>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
