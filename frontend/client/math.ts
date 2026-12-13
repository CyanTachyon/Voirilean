import katex from "katex";
import { Marked } from "marked";
import type { DOMPurify } from "dompurify";
import { highlightCodeBlockHtml } from "./highlight";

export interface RenderedMathDocument {
  /** The browser must still pass this HTML through DOMPurify before insertion. */
  html: string;
  warnings: string[];
  mathCount: number;
}

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (character) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[character]!);
}

/** Use the same sanitizer policy for every rendered document and in security tests. */
export function sanitizeReadingHtml(html: string, purifier: Pick<DOMPurify, "sanitize">): string {
  return purifier.sanitize(html, {
    FORBID_TAGS: ["script", "style", "iframe", "object", "embed", "img", "audio", "video", "source", "link", "meta", "form", "input", "button"],
    FORBID_ATTR: ["src", "srcset"],
    RETURN_TRUSTED_TYPE: false,
  });
}

export interface DeclarationLink {
  name: string;
  path: string;
  line: number;
}

function validDeclarationTarget(link: DeclarationLink): boolean {
  return typeof link.name === "string" && Boolean(link.name) && !/\s/.test(link.name)
    && typeof link.path === "string" && /^(?:src|test)\/.*\.lean$/.test(link.path)
    && link.path.endsWith(".lean") && !/[\\:#?\u0000-\u0020\u007f]/.test(link.path)
    && link.path.split("/").every((segment) => /^[\p{L}\p{N}_.-]+$/u.test(segment) && segment !== "." && segment !== "..")
    && Number.isSafeInteger(link.line) && link.line > 0;
}

/** Link actual indexed declarations without changing any mathematical prose. */
export function linkDeclarationCodes(html: string, links: readonly DeclarationLink[], document: Pick<Document, "createElement">): string {
  const exact = new Map<string, DeclarationLink | null>();
  const suffixes = new Map<string, DeclarationLink | null>();
  const put = (map: Map<string, DeclarationLink | null>, key: string, link: DeclarationLink) => {
    if (!map.has(key)) { map.set(key, link); return; }
    const current = map.get(key);
    if (current && current.name === link.name && current.path === link.path && current.line === link.line) return;
    map.set(key, null);
  };
  for (const link of links) {
    if (!validDeclarationTarget(link)) continue;
    put(exact, link.name, link);
    const components = link.name.split(".");
    for (let index = 1; index < components.length; index++) put(suffixes, components.slice(index).join("."), link);
  }
  const template = document.createElement("template");
  template.innerHTML = html;
  for (const code of template.content.querySelectorAll("code")) {
    // Source blocks, existing links, and math are never rewritten.
    if (code.closest("pre, a, .katex") || code.querySelector("a")) continue;
    const identifier = code.textContent?.trim() ?? "";
    const target = exact.has(identifier) ? exact.get(identifier) : suffixes.get(identifier);
    if (!target) continue;
    const anchor = document.createElement("a");
    anchor.setAttribute("href", `/${target.path}#L${target.line}`);
    anchor.setAttribute("title", `${target.name} · ${target.path}:${target.line}`);
    anchor.className = "declaration-link";
    while (code.firstChild) anchor.appendChild(code.firstChild);
    code.appendChild(anchor);
  }
  return template.innerHTML;
}

export function safeNavigationUrl(value: string): string | null {
  const clean = value.trim();
  if (!clean || /[\u0000-\u0020\u007f]/.test(clean) || clean.startsWith("//")) return null;
  if (/^(https?:|mailto:)/i.test(clean)) return clean;
  if (/^[a-z][a-z\d+.-]*:/i.test(clean)) return null;
  return clean;
}

interface Group { text: string; end: number }

function escapedAt(source: string, index: number): boolean {
  let count = 0;
  while (index > 0 && source[--index] === "\\") count++;
  return count % 2 === 1;
}

function closing(source: string, delimiter: string, start: number): number {
  let index = source.indexOf(delimiter, start);
  while (index >= 0 && escapedAt(source, index)) index = source.indexOf(delimiter, index + delimiter.length);
  return index;
}

function group(source: string, start: number, open = "{", close = "}"): Group | null {
  while (/\s/.test(source[start] ?? "") && start < source.length) start++;
  if (source[start] !== open) return null;
  let depth = 1;
  for (let index = start + 1; index < source.length; index++) {
    if (escapedAt(source, index)) continue;
    if (source[index] === open) depth++;
    if (source[index] === close && --depth === 0) return { text: source.slice(start + 1, index), end: index + 1 };
  }
  return null;
}

function stripComments(source: string): string {
  return source.split("\n").map((line) => {
    for (let index = 0; index < line.length; index++) {
      if (line[index] === "%" && !escapedAt(line, index)) return line.slice(0, index);
    }
    return line;
  }).join("\n");
}

function readTexMacros(source: string): Record<string, string> {
  const macros: Record<string, string> = Object.create(null);
  const commands = /\\(?:newcommand|renewcommand|providecommand|DeclareMathOperator)\*?/g;
  let match: RegExpExecArray | null;
  while ((match = commands.exec(source))) {
    const name = group(source, commands.lastIndex);
    if (!name || !/^\\[a-zA-Z]+$/.test(name.text.trim())) continue;
    let next = name.end;
    const arity = group(source, next, "[", "]");
    if (arity) next = arity.end;
    // Optional default parameters require full TeX semantics: preserve them in source.
    if (group(source, next, "[", "]")) continue;
    const body = group(source, next);
    if (!body) continue;
    macros[name.text.trim()] = match[0].includes("DeclareMathOperator")
      ? `\\operatorname{${body.text}}` : body.text;
    commands.lastIndex = body.end;
  }
  return macros;
}

interface RenderContext {
  warnings: Set<string>;
  macros: Record<string, string>;
  mathCount: number;
  theoremNames: Record<string, string>;
  title: string;
  author: string;
  date: string;
}

function labelId(label: string): string { return `tex-${encodeURIComponent(label.trim())}`; }

function mathHtml(source: string, display: boolean, context: RenderContext): string {
  const labels: string[] = [];
  const equation = source.replace(/\\label\{([^{}]+)\}/g, (_, label: string) => {
    labels.push(label); return "";
  }).replace(/\\(?:nonumber|notag)\b/g, "");
  context.mathCount++;
  let html: string;
  try {
    html = katex.renderToString(equation, {
      displayMode: display, throwOnError: false, trust: false, strict: "ignore",
      maxExpand: 1000, maxSize: 20, output: "htmlAndMathml",
      // An equation cannot mutate the macro definitions used by another equation.
      macros: { ...context.macros },
    });
    if (html.includes('class="katex-error"')) context.warnings.add("部分公式包含 KaTeX 不支持的命令，已保留公式原文。");
  } catch {
    context.warnings.add("部分公式无法预览，已保留公式原文。");
    html = `<code class="math-error">${escapeHtml(source)}</code>`;
  }
  const anchors = labels.map((label) => `<span id="${escapeHtml(labelId(label))}"></span>`).join("");
  return `${anchors}<${display ? "div" : "span"} class="${display ? "math-block" : "math-inline"}">${html}</${display ? "div" : "span"}>`;
}

interface MathMatch { content: string; display: boolean; end: number }

function mathAt(source: string, index: number): MathMatch | null {
  let opening = "", delimiter = "", display = false;
  if (source.startsWith("$$", index)) { opening = "$$"; delimiter = "$$"; display = true; }
  else if (source[index] === "$" && !escapedAt(source, index)) { opening = "$"; delimiter = "$"; }
  else if (source.startsWith("\\[", index)) { opening = "\\["; delimiter = "\\]"; display = true; }
  else if (source.startsWith("\\(", index)) { opening = "\\("; delimiter = "\\)"; }
  if (!opening) return null;
  const end = closing(source, delimiter, index + opening.length);
  if (end < 0) return null;
  return { content: source.slice(index + opening.length, end), display, end: end + delimiter.length };
}

function readEnvironment(source: string, start: number, name: string): Group | null {
  const expressions = /\\(begin|end)\{([^{}]+)\}/g;
  expressions.lastIndex = start;
  let depth = 1;
  let match: RegExpExecArray | null;
  while ((match = expressions.exec(source))) {
    if (match[2] !== name) continue;
    depth += match[1] === "begin" ? 1 : -1;
    if (!depth) return { text: source.slice(start, match.index), end: expressions.lastIndex };
  }
  return null;
}

function splitItems(source: string): Array<{ label?: string; text: string }> {
  const tokens = /\\(?:begin\{([^{}]+)\}|end\{([^{}]+)\}|item\b)/g;
  let depth = 0, contentStart = 0;
  let currentLabel: string | undefined;
  const items: Array<{ label?: string; text: string }> = [];
  let started = false;
  let match: RegExpExecArray | null;
  while ((match = tokens.exec(source))) {
    if (match[1]) { depth++; continue; }
    if (match[2]) { depth--; continue; }
    if (depth !== 0) continue;
    if (started) items.push({ label: currentLabel, text: source.slice(contentStart, match.index) });
    const optional = group(source, tokens.lastIndex, "[", "]");
    currentLabel = optional?.text;
    contentStart = optional?.end ?? tokens.lastIndex;
    tokens.lastIndex = contentStart;
    started = true;
  }
  if (started) items.push({ label: currentLabel, text: source.slice(contentStart) });
  else if (source.trim()) items.push({ text: source });
  return items;
}

const mathEnvironments = new Set([
  "equation", "equation*", "align", "align*", "gather", "gather*",
  "multline", "multline*", "displaymath",
  "eqnarray", "eqnarray*", "flalign", "flalign*", "alignat", "alignat*",
]);
const defaultTheorems: Record<string, string> = {
  theorem: "Theorem", proposition: "Proposition", lemma: "Lemma", corollary: "Corollary",
  definition: "Definition", remark: "Remark", example: "Example", claim: "Claim",
  notation: "Notation", assumption: "Assumption", hypothesis: "Hypothesis",
  conjecture: "Conjecture", fact: "Fact", observation: "Observation",
  construction: "Construction", exercise: "Exercise",
};

const BLANK_LINE_RE = /\n\s*\n/y;
const TEX_COMMAND_RE = /\\([a-zA-Z]+\*?|[^a-zA-Z])/y;

function renderTexFragment(source: string, context: RenderContext, inlineOnly = false): string {
  const outputParts: string[] = [];
  const textParts: string[] = [];
  const flush = () => {
    if (textParts.length === 0) return;
    const joined = textParts.join("");
    textParts.length = 0;
    if (joined.trim()) outputParts.push(inlineOnly ? joined : `<p>${joined.trim()}</p>`);
  };
  for (let index = 0; index < source.length;) {
    const math = mathAt(source, index);
    if (math) {
      const rendered = mathHtml(math.content, math.display, context);
      if (math.display && !inlineOnly) { flush(); outputParts.push(rendered); }
      else textParts.push(rendered);
      index = math.end; continue;
    }
    const ch = source[index]!;
    if (ch !== "\\") {
      if (!inlineOnly && ch === "\n") {
        BLANK_LINE_RE.lastIndex = index;
        const blank = BLANK_LINE_RE.exec(source);
        if (blank) {
          flush();
          index = BLANK_LINE_RE.lastIndex;
          continue;
        }
      }
      if (ch === "~") textParts.push("&nbsp;");
      else textParts.push(escapeHtml(ch));
      index++; continue;
    }
    TEX_COMMAND_RE.lastIndex = index;
    const command = TEX_COMMAND_RE.exec(source);
    if (!command) { textParts.push("\\"); index++; continue; }
    const name = command[1]!;
    const end = index + command[0].length;
    const argument = group(source, end);
    const optional = group(source, end, "[", "]");
    if (["chapter", "section", "subsection", "subsubsection", "paragraph", "subparagraph"].includes(name.replace(/\*$/, "")) && argument) {
      flush();
      const level: Record<string, number> = { chapter: 1, section: 2, subsection: 3, subsubsection: 4, paragraph: 4, subparagraph: 5 };
      const headingLevel = level[name.replace(/\*$/, "")]!;
      outputParts.push(`<h${headingLevel} class="tex-heading">${renderTexFragment(argument.text, context, true)}</h${headingLevel}>`);
      index = argument.end; continue;
    }
    if (name === "verb" || name === "verb*") {
      const delim = source[end];
      if (delim && delim !== "\n") {
        const verbEnd = source.indexOf(delim, end + 1);
        if (verbEnd >= 0) {
          textParts.push(`<code>${escapeHtml(source.slice(end + 1, verbEnd))}</code>`);
          index = verbEnd + 1;
          continue;
        }
      }
    }
    if (name === "maketitle") {
      flush();
      outputParts.push(`<header class="tex-title"><h1>${renderTexFragment(context.title || "数学笔记", context, true)}</h1>`);
      if (context.author) outputParts.push(`<p>${renderTexFragment(context.author, context, true)}</p>`);
      if (context.date) outputParts.push(`<p>${renderTexFragment(context.date, context, true)}</p>`);
      outputParts.push("</header>");
      index = end; continue;
    }
    if (name === "begin" && argument) {
      const environment = argument.text;
      const content = readEnvironment(source, argument.end, environment);
      if (content) {
        flush();
        if (mathEnvironments.has(environment)) {
          const normalized = environment.replace(/\*$/, "");
          const equation = normalized === "align" || normalized === "eqnarray" || normalized === "flalign" || normalized === "alignat"
            ? `\\begin{aligned}${content.text}\\end{aligned}`
            : normalized === "gather" || normalized === "multline" ? `\\begin{gathered}${content.text}\\end{gathered}` : content.text;
          outputParts.push(mathHtml(equation, true, context));
        } else if (["itemize", "enumerate", "description"].includes(environment)) {
          const tag = environment === "enumerate" ? "ol" : "ul";
          outputParts.push(`<${tag}>${splitItems(content.text).map((item) => `<li>${item.label ? `<strong>${renderTexFragment(item.label, context, true)}</strong> ` : ""}${renderTexFragment(item.text, context)}</li>`).join("")}</${tag}>`);
        } else if (environment === "proof" || context.theoremNames[environment] || context.theoremNames[environment.replace(/\*$/, "")]) {
          const subtitle = group(content.text, 0, "[", "]");
          const title = environment === "proof"
            ? "Proof"
            : (context.theoremNames[environment] ?? context.theoremNames[environment.replace(/\*$/, "")]!);
          outputParts.push(`<section class="${environment === "proof" ? "tex-proof" : "tex-theorem"}"><h4>${escapeHtml(title)}${subtitle ? ` · ${renderTexFragment(subtitle.text, context, true)}` : ""}</h4>${renderTexFragment(subtitle ? content.text.slice(subtitle.end) : content.text, context)}${environment === "proof" ? '<span class="tex-qed" aria-label="end of proof">□</span>' : ""}</section>`);
        } else if (["abstract", "quote", "quotation", "center"].includes(environment)) {
          outputParts.push(`<section class="tex-${escapeHtml(environment)}">${environment === "abstract" ? "<h2>Abstract</h2>" : ""}${renderTexFragment(content.text, context)}</section>`);
        } else if (["verbatim", "lstlisting", "minted"].includes(environment)) {
          let codeBody = content.text;
          let codeLang = "";
          if (environment === "minted") {
            const langOpt = group(codeBody, 0, "[", "]");
            const langArg = group(codeBody, langOpt?.end ?? 0);
            if (langArg) {
              codeLang = langArg.text.trim();
              codeBody = codeBody.slice(langArg.end);
            }
          } else if (environment === "lstlisting") {
            const optArg = group(codeBody, 0, "[", "]");
            if (optArg) {
              const lm = /language\s*=\s*([A-Za-z0-9_+-]+)/i.exec(optArg.text);
              if (lm) codeLang = lm[1]!;
              codeBody = codeBody.slice(optArg.end);
            }
          }
          codeBody = codeBody.replace(/^\r?\n/, "");
          outputParts.push(highlightCodeBlockHtml(codeBody, codeLang));
        } else {
          context.warnings.add(`环境 ${environment} 使用原文展示。`);
          outputParts.push(`<details class="tex-fallback"><summary>未支持的 TeX 环境：${escapeHtml(environment)}</summary><pre>${escapeHtml(source.slice(index, content.end))}</pre></details>`);
        }
        index = content.end; continue;
      }
    }
    const formats: Record<string, string> = { texttt: "code", emph: "em", textit: "em", textbf: "strong", textrm: "span", textsf: "span", textsc: "span", underline: "u" };
    if (formats[name] && argument) {
      textParts.push(`<${formats[name]}>${name === "texttt" ? escapeHtml(argument.text.replace(/\\([_{}%&#$])/g, "$1")) : renderTexFragment(argument.text, context, true)}</${formats[name]}>`);
      index = argument.end; continue;
    }
    if (name === "label" && argument) { textParts.push(`<span id="${escapeHtml(labelId(argument.text))}"></span>`); index = argument.end; continue; }
    if (["ref", "eqref", "autoref"].includes(name) && argument) {
      textParts.push(`<a href="#${escapeHtml(labelId(argument.text))}">${name === "eqref" ? "(" : ""}${escapeHtml(argument.text)}${name === "eqref" ? ")" : ""}</a>`);
      index = argument.end; continue;
    }
    if (["cite", "citep", "citet"].includes(name) && (argument || optional)) {
      const target = argument ?? group(source, optional!.end);
      if (target) { textParts.push(`<span class="tex-citation">[${escapeHtml(target.text)}]</span>`); index = target.end; continue; }
    }
    if (name === "href" && argument) {
      const caption = group(source, argument.end);
      if (caption) {
        const url = safeNavigationUrl(argument.text);
        const captionHtml = renderTexFragment(caption.text, context, true);
        textParts.push(url ? `<a href="${escapeHtml(url)}" rel="noreferrer noopener">${captionHtml}</a>` : captionHtml);
        index = caption.end; continue;
      }
    }
    if (name === "url" && argument) {
      const url = safeNavigationUrl(argument.text);
      textParts.push(url ? `<a href="${escapeHtml(url)}" rel="noreferrer noopener">${escapeHtml(argument.text)}</a>` : escapeHtml(argument.text));
      index = argument.end; continue;
    }
    if (name === "footnote" && argument) { textParts.push(`<small class="tex-footnote"> (${renderTexFragment(argument.text, context, true)})</small>`); index = argument.end; continue; }
    if (["noindent", "centering", "small", "footnotesize", "normalfont", "qedhere"].includes(name)) { index = end; continue; }
    if (["par", "medskip", "bigskip", "smallskip"].includes(name)) { flush(); index = end; continue; }
    if (name === "\\" || name === "newline") { textParts.push("<br>"); index = end; continue; }
    if (/^[_{}%&#$]$/.test(name)) { textParts.push(escapeHtml(name)); index = end; continue; }
    if ([",", ";", ":", " ", "!"].includes(name)) { textParts.push(name === "!" ? "" : " "); index = end; continue; }
    // Filesystem, package, and shell commands are always literal text.
    context.warnings.add("部分 TeX 命令以原文保留；本视图不进行完整 TeX 排版。");
    textParts.push(`<code class="tex-unsupported">${escapeHtml(command[0] + (argument ? `{${argument.text}}` : ""))}</code>`);
    index = argument?.end ?? end;
  }
  flush();
  return outputParts.join("");
}

export function renderTex(source: string): RenderedMathDocument {
  const cleaned = stripComments(source);
  const context: RenderContext = {
    warnings: new Set(), macros: readTexMacros(cleaned), mathCount: 0,
    theoremNames: Object.assign(Object.create(null) as Record<string, string>, defaultTheorems),
    title: "", author: "", date: "",
  };
  const declarations = /\\(title|author|date|newtheorem)\*?/g;
  let match: RegExpExecArray | null;
  while ((match = declarations.exec(cleaned))) {
    const argument = group(cleaned, declarations.lastIndex);
    if (!argument) continue;
    if (match[1] !== "newtheorem") context[match[1] as "title" | "author" | "date"] = argument.text;
    else {
      const counter = group(cleaned, argument.end, "[", "]");
      const title = group(cleaned, counter?.end ?? argument.end);
      if (title) context.theoremNames[argument.text] = title.text;
    }
    declarations.lastIndex = argument.end;
  }
  const begin = cleaned.indexOf("\\begin{document}");
  const end = cleaned.lastIndexOf("\\end{document}");
  const body = begin >= 0 ? cleaned.slice(begin + "\\begin{document}".length, end >= begin ? end : undefined) : cleaned;
  const html = `<article class="tex-document">${renderTexFragment(body, context)}</article>`;
  return { html, warnings: [...context.warnings], mathCount: context.mathCount };
}

/** Raw Markdown HTML is displayed literally; generated HTML is sanitized in the browser. */
const markdown = new Marked({ gfm: true, breaks: false, renderer: {
  html({ text }) { return escapeHtml(text); },
  code({ text, lang }) { return highlightCodeBlockHtml(text, lang); },
} });

export function renderMarkdownMath(source: string): RenderedMathDocument {
  const context: RenderContext = { warnings: new Set(), macros: {}, mathCount: 0, theoremNames: Object.create(null) as Record<string, string>, title: "", author: "", date: "" };
  let prefix = "VLMATHTOKEN";
  while (source.includes(prefix)) prefix += "Q";
  const pieces: Array<{ key: string; html: string; display: boolean }> = [];
  const protectedParts: string[] = [];
  for (let index = 0; index < source.length;) {
    // Code fences and inline code retain their dollar signs as source.
    if (source[index] === "`" || (source[index] === "~" && source.startsWith("~~~", index))) {
      const character = source[index]!;
      let size = 1;
      while (source[index + size] === character) size++;
      const delimiter = character.repeat(size);
      const end = source.indexOf(delimiter, index + size);
      if (end >= 0) { protectedParts.push(source.slice(index, end + size)); index = end + size; continue; }
    }
    const math = mathAt(source, index);
    if (math) {
      const key = `${prefix}${pieces.length}END`;
      pieces.push({ key, html: mathHtml(math.content, math.display, context), display: math.display });
      protectedParts.push(math.display ? `\n\n${key}\n\n` : key);
      index = math.end;
    } else { protectedParts.push(source[index]!); index++; }
  }
  let html = markdown.parse(protectedParts.join(""), { async: false }) as string;
  for (const piece of pieces) {
    if (piece.display) html = html.replace(`<p>${piece.key}</p>`, () => piece.html);
    html = html.replaceAll(piece.key, () => piece.html);
  }
  return { html, warnings: [...context.warnings], mathCount: context.mathCount };
}

/** Only readable project documents are resolved; the API checks authoritative access. */
export function resolveDocumentLink(href: string, currentPath: string): { path: string; line?: number } | null {
  const safe = safeNavigationUrl(href);
  if (!safe || safe.startsWith("#") || /^(https?:|mailto:)/i.test(safe)) return null;
  let decoded: string;
  try { decoded = decodeURIComponent(safe); } catch { return null; }
  const [pathname, fragment] = decoded.split("#", 2);
  if (!pathname || pathname.includes("?") || pathname.includes("\\") || pathname.startsWith("//")) return null;
  const segments = pathname.startsWith("/") ? [] : currentPath.split("/").slice(0, -1);
  for (const part of pathname.split("/")) {
    if (part === "." || part === "") continue;
    if (part === "..") { if (!segments.length) return null; segments.pop(); }
    else segments.push(part);
  }
  const path = segments.join("/");
  if (!/\.(lean|tex|latex|md|markdown|json|toml|yaml|yml|bib|txt|py|sh)$/i.test(path)) return null;
  const line = fragment && /^(?:L|line-)?\d+$/.test(fragment) ? Number(fragment.replace(/^(L|line-)/, "")) : undefined;
  return { path, ...(line && line > 0 ? { line } : {}) };
}
