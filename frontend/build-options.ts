import type { BuildConfig } from "bun";
import { createHash } from "node:crypto";

const isProd = process.env.NODE_ENV !== "development";

export const browserBuildOptions = {
  target: "browser",
  minify: true,
  ...(isProd ? { define: { "process.env.NODE_ENV": '"production"' } } : {}),
} satisfies Partial<BuildConfig>;

/** Bun 1.4 embeds font URLs in CSS; emit woff2-only local demand-loaded files (stripping redundant woff/ttf fallbacks when woff2 exists). */
export function externalizeFonts(source: string) {
  const fonts = new Map<string, Uint8Array>();
  const extensions: Record<string,string> = {"font/woff2":"woff2","font/woff":"woff","font/ttf":"ttf",
    "application/font-woff":"woff","application/x-font-ttf":"ttf","application/x-font-truetype":"ttf"};
  const pruned = source.replace(/@font-face\{[^}]*\}/g, (block) => {
    if (!block.includes("data:font/woff2;base64,")) return block;
    return block.replace(/,\s*url\([^)]+\)\s*format\(["']?(?:woff|truetype)["']?\)/g, "");
  });
  const css = pruned.replace(/url\((["']?)data:([^;,]+);base64,([A-Za-z0-9+/=]+)\1\)/g,
    (original, _quote, mime: string, data: string) => {
      const extension = extensions[mime];
      if (!extension) return original;
      const bytes = Buffer.from(data,"base64");
      const name = "math-" + createHash("sha256").update(bytes).digest("hex").slice(0,20) + "." + extension;
      fonts.set(name,bytes);
      return 'url("/assets/' + name + '")';
    });
  return {css,fonts};
}
