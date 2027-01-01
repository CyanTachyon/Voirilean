import type {
  PanelCardDetailResponse,
  ProjectSummary,
  Snapshot,
} from "../schema";
import type { UniverseCardGraph } from "../useSnapshot";

export type ThemeMode = "light" | "dark";
export type SpatialScope = "universe" | "project";

export interface SpatialCameraCommand {
  seq: number;
  kind: "universe" | "project" | "card";
  cardCode?: string;
}

export interface SpatialSceneProps {
  projects: ProjectSummary[];
  activeProjectId: string;
  snapshot: Snapshot | null;
  universeGraphs: Record<string, UniverseCardGraph>;
  scope: SpatialScope;
  landingActive: boolean;
  suspended?: boolean;
  cameraCmd: SpatialCameraCommand | null;
  onConsumeCameraCmd?: (seq: number) => void;
  onScopeChange: (scope: SpatialScope, focusedBodyId?: string | null) => void;
  onSelectProject: (projectId: string) => void;
  onOpenDossier: (cardCode: string, prefetchedDetail?: PanelCardDetailResponse | null) => void;
  onSwitchTo2D: () => void;
}

export interface DayNightTransitionProps {
  transitioning: boolean;
  active: boolean;
  fromTheme: ThemeMode;
  toTheme: ThemeMode;
  originX?: number;
  originY?: number;
  durationMs: number;
  animation?: Animation | null;
}
