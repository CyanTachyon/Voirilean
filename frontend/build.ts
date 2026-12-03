import { basename, dirname, resolve } from "node:path";
import { createHash } from "node:crypto";
import { cpSync, existsSync, mkdirSync } from "node:fs";
import { browserBuildOptions, externalizeFonts } from "./build-options";

const root = import.meta.dir;
const distDir = resolve(root, "dist");

const result = await Bun.build({
  entrypoints: [resolve(root, "index.html")],
  outdir: distDir,
  ...browserBuildOptions,
  sourcemap: "external",
  splitting: true,
  naming: { asset: "assets/[name]-[hash].[ext]", chunk: "chunks/[name]-[hash].[ext]", entry: "[name].[ext]" },
});

if (!result.success) {
  for (const log of result.logs) console.error(log);
  process.exit(1);
}

const styles = new Map<string, string>();
let fontCount = 0;
for (const output of result.outputs) {
  if (!output.path.endsWith(".css")) continue;
  const extracted = externalizeFonts(await output.text());
  for (const [name, bytes] of extracted.fonts) await Bun.write(resolve(distDir, "assets", name), bytes);
  fontCount += extracted.fonts.size;
  const name = "style-" + createHash("sha256").update(extracted.css).digest("hex").slice(0, 20) + ".css";
  await Bun.write(resolve(dirname(output.path), name), extracted.css);
  styles.set(basename(output.path), name);
}

for (const output of result.outputs) {
  if (!output.path.endsWith(".html")) continue;
  let html = await output.text();
  for (const [before, after] of styles) html = html.replaceAll(before, after);
  await Bun.write(output.path, html);
}

const monitorSrc = resolve(root, "monitor");
if (existsSync(monitorSrc)) {
  const monitorDist = resolve(distDir, "monitor");
  mkdirSync(monitorDist, { recursive: true });
  cpSync(monitorSrc, monitorDist, { recursive: true });
}

console.log(`Built ${result.outputs.length + fontCount} local assets -> dist/`);
