import * as THREE from "three";

export function srgbColor(hex: number): THREE.Color {
  return new THREE.Color().setHex(hex, THREE.LinearSRGBColorSpace);
}

export function disposeObjectTree(
  root: THREE.Object3D,
  opts?: { removeFromParent?: boolean; clearChildren?: boolean },
): void {
  const geometries = new Set<THREE.BufferGeometry>();
  const materials = new Set<THREE.Material>();
  root.traverse(obj => {
    const mesh = obj as THREE.Mesh;
    if (mesh.geometry && typeof mesh.geometry.dispose === "function") geometries.add(mesh.geometry);
    const mat = mesh.material;
    if (Array.isArray(mat)) {
      for (const m of mat) materials.add(m);
    } else if (mat && typeof mat.dispose === "function") {
      materials.add(mat);
    }
  });
  for (const g of geometries) g.dispose();
  for (const m of materials) m.dispose();
  if (opts?.clearChildren) root.clear();
  if (opts?.removeFromParent) root.parent?.remove(root);
}

export function disposeWebGLRenderer(renderer: THREE.WebGLRenderer): void {
  renderer.renderLists.dispose();
  renderer.dispose();
  renderer.forceContextLoss();
}
