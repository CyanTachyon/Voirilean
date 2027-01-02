import { useEffect, useMemo, useRef, useState } from "react";
import { ArrowUpRight, X } from "lucide-react";
import { fetchPanelCardDetail } from "../api";
import { CARD_KIND_LABELS, CARD_STATUS_META } from "../domain";
import { durationMs, setBoundedCache } from "../format";
import type { PanelCardDetailResponse, ProgressNode } from "../schema";

export interface SpatialCardPreviewProps {
  active: boolean;
  projectId: string;
  stateVersion: number;
  node: ProgressNode | null;
  edges: readonly { source: string; target: string }[];
  dark?: boolean;
  ariaLabel: string;
  reducedMotion: boolean;
  onClose: () => void;
  onOpenDossier: (cardCode: string, detail: PanelCardDetailResponse | null) => void;
  previewRef?: React.RefObject<HTMLElement | null>;
}

export function useCardPreviewDetailCache() {
  const cacheRef = useRef<Map<string, PanelCardDetailResponse>>(new Map());
  return cacheRef;
}

export function SpatialCardPreview({
  active,
  projectId,
  stateVersion,
  node,
  edges,
  dark = false,
  ariaLabel,
  reducedMotion,
  onClose,
  onOpenDossier,
  previewRef,
  cacheRef,
}: SpatialCardPreviewProps & { cacheRef: React.MutableRefObject<Map<string, PanelCardDetailResponse>> }) {
  const [detail, setDetail] = useState<PanelCardDetailResponse | null>(null);
  const [loading, setLoading] = useState(false);

  const nodeId = node?.id ?? null;
  const upstreamCount = useMemo(() => {
    if (!nodeId) return 0;
    let count = 0;
    for (const e of edges) {
      if (e.target === nodeId) count++;
    }
    return count;
  }, [nodeId, edges]);

  useEffect(() => {
    if (!active || !projectId || !nodeId) {
      setDetail(null);
      setLoading(false);
      return;
    }
    const cacheKey = `${projectId}:${stateVersion}:${nodeId}`;
    const cached = cacheRef.current.get(cacheKey);
    if (cached) {
      cacheRef.current.delete(cacheKey);
      cacheRef.current.set(cacheKey, cached);
      setDetail(cached);
      setLoading(false);
      return;
    }
    const ac = new AbortController();
    setDetail(prev => (prev && prev.projectId === projectId && prev.code === nodeId ? prev : null));
    setLoading(true);
    void fetchPanelCardDetail(projectId, nodeId, ac.signal)
      .then(next => {
        if (ac.signal.aborted) return;
        setBoundedCache(cacheRef.current, cacheKey, next, 64);
        setDetail(next);
      })
      .catch(() => {
        if (!ac.signal.aborted) setDetail(null);
      })
      .finally(() => {
        if (!ac.signal.aborted) setLoading(false);
      });
    return () => ac.abort();
  }, [active, projectId, nodeId, stateVersion, cacheRef]);

  const previewDetail = detail && detail.projectId === projectId && detail.code === nodeId ? detail : null;
  const leanCount = useMemo(
    () => (previewDetail ? previewDetail.ownedPaths.filter(p => p.endsWith(".lean")).length : 0),
    [previewDetail],
  );

  if (!active || !node) return null;

  return (
    <aside
      ref={previewRef}
      className={`cosmos-preview vl-glass${dark ? " cosmos-hud-dark" : ""}`}
      style={{ fontVariantNumeric: "tabular-nums", animation: reducedMotion ? "none" : undefined }}
      aria-label={ariaLabel}
    >
      <div className="cosmos-preview-head">
        <div className="cosmos-preview-bar">
          <div className="cosmos-preview-meta">
            <span className={`vl-dot dot-${node.status}`} />
            <code className="cosmos-preview-code">{node.id}</code>
            <span className="cosmos-preview-kind">{CARD_KIND_LABELS[node.cardKind] || node.cardKind}</span>
            <span className="cosmos-preview-status">{CARD_STATUS_META[node.status]?.label || node.status}</span>
          </div>
          <button type="button" className="cosmos-preview-close" onClick={onClose} aria-label="关闭预览">
            <X size={14} />
          </button>
        </div>
        <h3 className="cosmos-preview-title">{node.title}</h3>
        {node.parentCardCode && (
          <div className="cosmos-preview-lineage">
            拆自 <code>{node.parentCardCode}</code> · D{node.splitDepth}
          </div>
        )}
      </div>
      <div className="cosmos-preview-stats">
        <div className="cosmos-preview-stat">
          <span>完成耗时</span>
          <strong className="mono">
            {previewDetail ? durationMs(previewDetail.completionDurationMs) : loading ? <span className="vl-inline-skel" aria-label="加载中" /> : "—"}
          </strong>
        </div>
        <div className="cosmos-preview-stat">
          <span>前置依赖</span>
          <strong className="mono">{previewDetail ? previewDetail.dependsOn.length : upstreamCount}</strong>
        </div>
        <div className="cosmos-preview-stat">
          <span>源码文件</span>
          <strong className="mono">
            {previewDetail ? leanCount : loading ? <span className="vl-inline-skel" aria-label="加载中" /> : "—"}
          </strong>
        </div>
      </div>
      <button type="button" className="cosmos-preview-action" onClick={() => onOpenDossier(node.id, previewDetail)}>
        <span>档案</span>
        <ArrowUpRight size={14} className="cosmos-preview-action-icon" aria-hidden="true" />
      </button>
    </aside>
  );
}
