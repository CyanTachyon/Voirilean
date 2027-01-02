import { basename, dirname, relative, resolve } from "node:path";
import { createHash } from "node:crypto";
import { rmSync } from "node:fs";
import { browserBuildOptions, externalizeFonts } from "./build-options";

const root = import.meta.dir;
const distDir = resolve(root, "dist");

rmSync(distDir, { recursive: true, force: true });

const result = await Bun.build({
  entrypoints: [resolve(root, "index.html")],
  outdir: distDir,
  ...browserBuildOptions,
  sourcemap: process.env.SOURCEMAP === "1" || process.env.NODE_ENV === "development" ? "external" : "none",
  splitting: true,
  naming: { asset: "assets/[name]-[hash].[ext]", chunk: "chunks/[name]-[hash].[ext]", entry: "[name].[ext]" },
});

if (!result.success) {
  for (const log of result.logs) console.error(log);
  process.exit(1);
}

const styles = new Map<string, string>();
let fontCount = 0;
const htmlOutputs = result.outputs.filter((o) => o.path.endsWith(".html"));
const htmlTexts = new Map<string, string>();
for (const h of htmlOutputs) {
  htmlTexts.set(h.path, await h.text());
}

for (const output of result.outputs) {
  if (!output.path.endsWith(".css")) continue;
  const origBase = basename(output.path);
  const extracted = externalizeFonts(await output.text());
  for (const [name, bytes] of extracted.fonts) await Bun.write(resolve(distDir, "assets", name), bytes);
  fontCount += extracted.fonts.size;

  // Rewrite HTML-referenced entry CSS to hashed style-<hash>.css and remove raw file.
  const referencedInHtml = [...htmlTexts.values()].some((t) => t.includes(origBase));
  // Remove unreferenced duplicate lazy CSS chunks emitted by Bun splitting (all rules are already bundled in HTML-referenced style-*.css)
  if (!referencedInHtml) {
    rmSync(output.path, { force: true });
    rmSync(output.path + ".map", { force: true });
    continue;
  }
  const name = "style-" + createHash("sha256").update(extracted.css).digest("hex").slice(0, 20) + ".css";
  await Bun.write(resolve(dirname(output.path), name), extracted.css);
  styles.set(origBase, name);
  if (name !== origBase) {
    rmSync(output.path, { force: true });
    rmSync(output.path + ".map", { force: true });
  }
}

const jsEntry = result.outputs.find((o) => o.kind === "entry-point" && o.path.endsWith(".js"));
if (!jsEntry || !(await Bun.file(jsEntry.path).text()).includes('getElementById("root")')) {
  console.error("Missing valid #root-mounting JS entry-point in Bun.build outputs");
  process.exit(1);
}
const jsEntryHref = "/" + relative(distDir, jsEntry.path).replaceAll("\\", "/");

for (const [path, rawHtml] of htmlTexts) {
  let html = rawHtml.replaceAll('href="./', 'href="/').replaceAll('src="./', 'src="/');
  for (const [before, after] of styles) html = html.replaceAll(before, after);
  // Guard against Bun HTML bundler referencing a non-entry shared chunk instead of the true JS entry-point.
  html = html.replace(/(<script\b[^>]*type="module"[^>]*\bsrc=")[^"]+(")/i, `$1${jsEntryHref}$2`);
  await Bun.write(path, html);
}

// Guard against Bun emitting broken root-relative chunk imports (e.g. from"/foo.js" instead of "./foo.js")
const brokenChunkImportRe = /(?:from|import\s*\()\s*["']\/(?!chunks\/)/;
for (const output of result.outputs) {
  if (!output.path.endsWith(".js")) continue;
  const text = await Bun.file(output.path).text();
  if (brokenChunkImportRe.test(text)) {
    console.error(`Broken root-relative chunk import detected in ${output.path}`);
    process.exit(1);
  }
}

console.log(`Built ${result.outputs.length + fontCount} local assets -> dist/`);
