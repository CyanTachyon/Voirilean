import { watch } from "node:fs";
import { resolve } from "node:path";

const root = import.meta.dir;
const distDir = resolve(root, "dist");
const port = Number(process.env.PORT ?? "4179");
const host = process.env.HOST ?? "127.0.0.1";
const backendUrl = (process.env.BACKEND_URL ?? "https://lean.voirilyn.cn").replace(/\/+$/, "");

const apiPrefixes = ["/api/", "/work/", "/ws/", "/health"];

let building = false;
let pending = false;

async function runBuild(reason: string): Promise<void> {
  if (building) {
    pending = true;
    return;
  }
  building = true;
  const started = Date.now();
  try {
    const proc = Bun.spawn(["bun", "run", resolve(root, "build.ts")], {
      cwd: root,
      stdout: "inherit",
      stderr: "inherit",
      env: { ...process.env, NODE_ENV: "development" },
    });
    const code = await proc.exited;
    const elapsed = Date.now() - started;
    if (code === 0) {
      console.log(`[dev] rebuilt (${reason}) in ${elapsed}ms`);
    } else {
      console.error(`[dev] build failed (${reason}) with exit code ${code}`);
    }
  } finally {
    building = false;
    if (pending) {
      pending = false;
      void runBuild("queued");
    }
  }
}

function shouldProxy(pathname: string): boolean {
  return apiPrefixes.some((p) => pathname === p.slice(0, -1) || pathname.startsWith(p));
}

await runBuild("initial");

let debounceTimer: Timer | undefined;
const triggerRebuild = (event: string, filename: string | null) => {
  if (!filename) return;
  if (debounceTimer) clearTimeout(debounceTimer);
  debounceTimer = setTimeout(() => {
    void runBuild(`${event}:${filename}`);
  }, 150);
};

watch(resolve(root, "client"), { recursive: true }, triggerRebuild);
watch(resolve(root, "index.html"), triggerRebuild);

const server = Bun.serve({
  hostname: host,
  port,
  async fetch(req) {
    const url = new URL(req.url);
    if (shouldProxy(url.pathname)) {
      const target = `${backendUrl}${url.pathname}${url.search}`;
      const headers = new Headers(req.headers);
      headers.delete("host");
      headers.delete("accept-encoding");
      headers.set("origin", backendUrl);
      headers.set("referer", `${backendUrl}/`);
      try {
        const res = await fetch(target, {
          method: req.method,
          headers,
          body: req.method === "GET" || req.method === "HEAD" ? undefined : req.body,
          redirect: "manual",
        });
        const resHeaders = new Headers(res.headers);
        resHeaders.delete("content-encoding");
        resHeaders.delete("content-length");
        resHeaders.delete("transfer-encoding");
        console.log(`[proxy] ${req.method} ${url.pathname}${url.search} -> ${res.status}`);
        return new Response(res.body, {
          status: res.status,
          statusText: res.statusText,
          headers: resHeaders,
        });
      } catch (err) {
        const message = err instanceof Error ? err.message : String(err);
        console.error(`[proxy] ${req.method} ${url.pathname}${url.search} -> 502 (${message})`);
        return Response.json(
          { error: "Backend unavailable", backendUrl, detail: message },
          { status: 502 },
        );
      }
    }

    const pathname = url.pathname === "/" ? "/index.html" : url.pathname;
    const safePath = pathname.replace(/\.\./g, "");
    const file = Bun.file(`${distDir}${safePath}`);
    if (await file.exists()) {
      return new Response(file);
    }
    return new Response(Bun.file(`${distDir}/index.html`));
  },
});

console.log(`[dev] http://${server.hostname}:${server.port} -> backend proxy ${backendUrl}`);
