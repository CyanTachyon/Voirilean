import katex from "katex";
import { Marked } from "marked";
import type { DOMPurify } from "dompurify";
import { escapeHtml, highlightCodeBlockHtml } from "./highlight";

export interface RenderedMathDocument {
  /** The browser must still pass this HTML through DOMPurify before insertion. */
  html: string;
  warnings: string[];
  mathCount: number;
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
    && !/[\\:#?\u0000-\u0020\u007f]/.test(link.path)
    && link.path.split("/").every((segment) => /^[\p{L}\p{N}_.-]+$/u.test(segment) && segment !== "." && segment !== "..")
    && Number.isSafeInteger(link.line) && link.line > 0;
}

/** Link actual indexed declarations without changing any mathematical prose. */
export function linkDeclarationCodes(
  html: string,
  links: readonly DeclarationLink[],
  document: Pick<Document, "createElement">,
  projectId?: string,
): string {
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
    const href = projectId
      ? `/?projectId=${encodeURIComponent(projectId)}&sub=lean&leanMode=reader&doc=${encodeURIComponent(target.path)}&line=${target.line}`
      : `/${target.path}#L${target.line}`;
    anchor.setAttribute("href", href);
    anchor.setAttribute("title", `${target.name} · ${target.path}:${target.line}`);
    anchor.className = "declaration-link";
    while (code.firstChild) anchor.appendChild(code.firstChild);
    code.appendChild(anchor);
  }
  return template.innerHTML;
}

/** Insert <wbr> hints after path separators so long inline code paths never split file extensions. */
export function insertCodePathBreaks(html: string, document: Pick<Document, "createElement">): string {
  const template = document.createElement("template");
  template.innerHTML = html;
  const breakTextNode = (node: Text) => {
    const text = node.nodeValue || "";
    if (!text.includes("/") && (text.match(/\./g)?.length ?? 0) <= 1) return;
    const parts = text.split(/([./])/);
    if (parts.length <= 1) return;
    const frag = document.createElement("template").content;
    for (let i = 0; i < parts.length; i++) {
      const part = parts[i]!;
      if (part) frag.appendChild(node.ownerDocument!.createTextNode(part));
      const canBreak =
        part === "/" ||
        (part === "." && !/^(lean|tex|md|json|toml|lake|txt)$/i.test(parts[i + 1] || ""));
      if (canBreak) frag.appendChild(document.createElement("wbr"));
    }
    node.parentNode?.replaceChild(frag, node);
  };
  for (const code of template.content.querySelectorAll("code")) {
    if (code.closest("pre, .katex")) continue;
    const target = code.querySelector("a") || code;
    for (const child of [...target.childNodes]) {
      if (child.nodeType === 3) breakTextNode(child as Text);
    }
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

const DEFAULT_KATEX_MACROS: Record<string, string> = {
  "\\varprojlim": "\\operatorname*{\\underleftarrow{\\lim}}",
  "\\varinjlim": "\\operatorname*{\\underrightarrow{\\lim}}",
  "\\colim": "\\operatorname*{colim}",
  "\\Spec": "\\operatorname{Spec}",
  "\\Hom": "\\operatorname{Hom}",
  "\\End": "\\operatorname{End}",
  "\\Aut": "\\operatorname{Aut}",
  "\\id": "\\operatorname{id}",
};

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
      macros: { ...DEFAULT_KATEX_MACROS, ...context.macros },
    });
    if (html.includes('class="katex-error"')) context.warnings.add("部分公式包含扩展 TeX 宏或非标准语法，已保留对应片段原文。");
  } catch {
    context.warnings.add("部分公式无法预览，已保留公式原文。");
    html = `<code class="math-error">${escapeHtml(source)}</code>`;
  }
  const anchors = labels.map((label) => `<span id="${escapeHtml(labelId(label))}"></span>`).join("");
  const ariaAttr = equation.trim() ? ` role="math" aria-label="${escapeHtml(equation.trim())}"` : "";
  return `${anchors}<${display ? "div" : "span"} class="${display ? "math-block" : "math-inline"}"${ariaAttr}>${html}</${display ? "div" : "span"}>`;
}

interface MathMatch { content: string; display: boolean; end: number }

const MATH_DELIMITERS: readonly [string, string, boolean][] = [
  ["$$", "$$", true],
  ["$", "$", false],
  ["\\[", "\\]", true],
  ["\\(", "\\)", false],
];

function mathAt(source: string, index: number): MathMatch | null {
  for (const [open, close, display] of MATH_DELIMITERS) {
    if (!source.startsWith(open, index) || (open === "$" && escapedAt(source, index))) continue;
    if (open === "\\[") {
      // Balance Pandoc-escaped inner \[...\] brackets inside display math \[ ... \]
      let depth = 1;
      let pos = index + open.length;
      while (pos < source.length) {
        const nextOpen = closing(source, "\\[", pos);
        const nextClose = closing(source, "\\]", pos);
        if (nextClose < 0) return null;
        if (nextOpen >= 0 && nextOpen < nextClose) {
          depth++;
          pos = nextOpen + 2;
        } else {
          depth--;
          if (depth === 0) return { content: source.slice(index + open.length, nextClose), display, end: nextClose + 2 };
          pos = nextClose + 2;
        }
      }
      return null;
    }
    const end = closing(source, close, index + open.length);
    return end < 0 ? null : { content: source.slice(index + open.length, end), display, end: end + close.length };
  }
  return null;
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

const HEADING_LEVELS: Record<string, number> = {
  chapter: 1, section: 2, subsection: 3, subsubsection: 4, paragraph: 4, subparagraph: 5,
};
const INLINE_FORMATS: Record<string, string> = {
  texttt: "code", code: "code", lean: "code", nolinkurl: "code",
  emph: "em", textit: "em", textbf: "strong", textrm: "span", textsf: "span", textsc: "span", underline: "u",
};
const IGNORED_TEX_COMMANDS = new Set(["noindent", "centering", "small", "footnotesize", "normalfont", "qedhere"]);
const FLUSH_TEX_COMMANDS = new Set(["par", "medskip", "bigskip", "smallskip"]);
const SPACE_TEX_COMMANDS = new Set([",", ";", ":", " ", "!"]);
const LIST_ENVS = new Set(["itemize", "enumerate", "description"]);
const SECTION_ENVS = new Set(["abstract", "quote", "quotation", "center"]);
const CODE_ENVS = new Set(["verbatim", "lstlisting", "minted"]);
const REF_COMMANDS = new Set(["ref", "eqref", "autoref"]);
const CITE_COMMANDS = new Set(["cite", "citep", "citet"]);
const ALIGNED_MATH_ENVS = new Set(["align", "eqnarray", "flalign", "alignat"]);
const GATHERED_MATH_ENVS = new Set(["gather", "multline"]);

const BLANK_LINE_RE = /\n\s*\n/y;
const TEX_COMMAND_RE = /\\([a-zA-Z]+\*?|[^a-zA-Z])/y;
const TEX_ACCENTS: Record<string, Record<string, string>> = {
  "'": { a: "á", e: "é", i: "í", o: "ó", u: "ú", c: "ć", n: "ń", y: "ý", A: "Á", E: "É", I: "Í", O: "Ó", U: "Ú" },
  "`": { a: "à", e: "è", i: "ì", o: "ò", u: "ù", A: "À", E: "È", I: "Ì", O: "Ò", U: "Ù" },
  "^": { a: "â", e: "ê", i: "î", o: "ô", u: "û", A: "Â", E: "Ê", I: "Î", O: "Ô", U: "Û" },
  "\"": { a: "ä", e: "ë", i: "ï", o: "ö", u: "ü", y: "ÿ", A: "Ä", E: "Ë", I: "Ï", O: "Ö", U: "Ü" },
  "~": { a: "ã", n: "ñ", o: "õ", A: "Ã", N: "Ñ", O: "Õ" },
  c: { c: "ç", C: "Ç", s: "ş", S: "Ş" },
  v: { c: "č", C: "Č", s: "š", S: "Š", z: "ž", Z: "Ž", r: "ř", R: "Ř", e: "ě", E: "Ě", n: "ň", N: "Ň", d: "ď", D: "Ď", t: "ť", T: "Ť" },
  H: { o: "ő", O: "Ő", u: "ű", U: "Ű" },
  u: { a: "ă", A: "Ă", g: "ğ", G: "Ğ" },
};

function splitTexDelimited(source: string, mode: "row" | "cell"): string[] {
  const parts: string[] = [];
  let braceDepth = 0;
  let inMath = false;
  let start = 0;
  for (let i = 0; i < source.length;) {
    const ch = source[i]!;
    if (ch === "$" && !escapedAt(source, i)) {
      if (source[i + 1] === "$") i += 2;
      else { inMath = !inMath; i++; }
      continue;
    }
    if (!inMath) {
      if (ch === "{" && !escapedAt(source, i)) { braceDepth++; i++; continue; }
      if (ch === "}" && !escapedAt(source, i) && braceDepth > 0) { braceDepth--; i++; continue; }
      if (braceDepth === 0) {
        if (mode === "row" && ch === "\\" && source[i + 1] === "\\" && !escapedAt(source, i)) {
          parts.push(source.slice(start, i));
          i += 2;
          if (source[i] === "*") i++;
          const opt = group(source, i, "[", "]");
          if (opt) i = opt.end;
          start = i;
          continue;
        }
        if (mode === "cell" && ch === "&" && !escapedAt(source, i)) {
          parts.push(source.slice(start, i));
          i++;
          start = i;
          continue;
        }
      }
    }
    i++;
  }
  parts.push(source.slice(start));
  return parts;
}

function renderTexTabular(rawBody: string, hasWidthArg: boolean, context: RenderContext): string {
  let pos = 0;
  const optPos = group(rawBody, pos, "[", "]");
  if (optPos) pos = optPos.end;
  if (hasWidthArg) {
    const wArg = group(rawBody, pos);
    if (wArg) pos = wArg.end;
  }
  const specArg = group(rawBody, pos);
  const aligns: string[] = [];
  if (specArg) {
    pos = specArg.end;
    for (const ch of specArg.text) {
      if (ch === "l") aligns.push("left");
      else if (ch === "c") aligns.push("center");
      else if (ch === "r") aligns.push("right");
    }
  }
  const ruleRe = /\\(?:hline|toprule|midrule|bottomrule)\b|\\(?:cline|cmidrule)(?:\([^)]*\))?\{[^{}]*\}/g;
  const rawRows = splitTexDelimited(rawBody.slice(pos), "row");
  const rows: { cells: string[]; hadLeadingRule: boolean }[] = [];
  for (const rawRow of rawRows) {
    const trimmed = rawRow.trim();
    if (!trimmed) continue;
    const hadLeadingRule = /^\\(?:hline|midrule)\b/.test(trimmed);
    const cleaned = trimmed.replace(ruleRe, "").trim();
    if (!cleaned) continue;
    rows.push({
      cells: splitTexDelimited(cleaned, "cell").map(c => renderTexFragment(c.trim(), context, true)),
      hadLeadingRule,
    });
  }
  if (rows.length === 0) return "";
  const hasHeader = rows.length >= 2 && rows[1]!.hadLeadingRule;
  const renderRow = (cells: string[], cellTag: "th" | "td") =>
    `<tr>${cells.map((html, ci) => {
      const al = aligns[ci];
      const attr = al && al !== "left" ? ` style="text-align:${al}"` : "";
      return `<${cellTag}${attr}>${html}</${cellTag}>`;
    }).join("")}</tr>`;
  const thead = hasHeader ? `<thead>${renderRow(rows[0]!.cells, "th")}</thead>` : "";
  const bodyRows = (hasHeader ? rows.slice(1) : rows).map(r => renderRow(r.cells, "td")).join("");
  return `<div class="tex-table-wrap"><table class="tex-table">${thead}<tbody>${bodyRows}</tbody></table></div>`;
}

function renderTexFragment(source: string, context: RenderContext, inlineOnly = false): string {
  const outputParts: string[] = [];
  const textParts: string[] = [];
  const flush = () => {
    if (textParts.length === 0) return;
    const joined = textParts.join("");
    textParts.length = 0;
    const trimmed = joined.trim();
    if (!trimmed) return;
    if (inlineOnly || /^(?:<span id="[^"]+"><\/span>\s*)+$/.test(trimmed)) outputParts.push(trimmed);
    else outputParts.push(`<p>${trimmed}</p>`);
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
        if (BLANK_LINE_RE.exec(source)) { flush(); index = BLANK_LINE_RE.lastIndex; continue; }
      }
      if (ch === "-") {
        if (source.startsWith("---", index)) { textParts.push("—"); index += 3; continue; }
        if (source.startsWith("--", index)) { textParts.push("–"); index += 2; continue; }
      }
      if (ch === "`" && source.startsWith("``", index)) { textParts.push("“"); index += 2; continue; }
      if (ch === "'" && source.startsWith("''", index)) { textParts.push("”"); index += 2; continue; }
      textParts.push(ch === "~" ? "&nbsp;" : escapeHtml(ch));
      index++; continue;
    }
    TEX_COMMAND_RE.lastIndex = index;
    const command = TEX_COMMAND_RE.exec(source);
    if (!command) { textParts.push("\\"); index++; continue; }
    const name = command[1]!;
    const baseName = name.replace(/\*$/, "");
    const end = index + command[0].length;
    const argument = group(source, end);
    const optional = group(source, end, "[", "]");

    const headingLevel = HEADING_LEVELS[baseName];
    if (headingLevel && argument) {
      flush();
      outputParts.push(`<h${headingLevel} class="tex-heading">${renderTexFragment(argument.text, context, true)}</h${headingLevel}>`);
      index = argument.end; continue;
    }
    if (baseName === "verb") {
      const delim = source[end];
      const verbEnd = delim && delim !== "\n" ? source.indexOf(delim, end + 1) : -1;
      if (verbEnd >= 0) {
        textParts.push(`<code>${escapeHtml(source.slice(end + 1, verbEnd))}</code>`);
        index = verbEnd + 1; continue;
      }
    }
    if ((name === "title" || name === "author" || name === "date") && argument) {
      index = argument.end; continue;
    }
    if (name === "maketitle") {
      flush();
      const rawTitle = (context.title || "数学笔记").trim();
      const breakMatch = /\\\\(?:\s*\[[^\]]*\])?/.exec(rawTitle);
      const mainTitle = breakMatch ? rawTitle.slice(0, breakMatch.index).trim() : rawTitle;
      const subTitle = breakMatch ? rawTitle.slice(breakMatch.index + breakMatch[0].length).trim() : "";
      outputParts.push(
        `<header class="tex-title"><h1>${renderTexFragment(mainTitle || "数学笔记", context, true)}</h1>`
        + (subTitle ? `<p class="tex-subtitle">${renderTexFragment(subTitle, context, true)}</p>` : "")
        + (context.author ? `<p>${renderTexFragment(context.author, context, true)}</p>` : "")
        + (context.date ? `<p>${renderTexFragment(context.date, context, true)}</p>` : "")
        + "</header>",
      );
      index = end; continue;
    }
    if (name === "begin" && argument) {
      const environment = argument.text;
      const content = readEnvironment(source, argument.end, environment);
      if (content) {
        flush();
        const envBase = environment.replace(/\*$/, "");
        if (mathEnvironments.has(environment)) {
          const equation = ALIGNED_MATH_ENVS.has(envBase)
            ? `\\begin{aligned}${content.text}\\end{aligned}`
            : GATHERED_MATH_ENVS.has(envBase) ? `\\begin{gathered}${content.text}\\end{gathered}` : content.text;
          outputParts.push(mathHtml(equation, true, context));
        } else if (LIST_ENVS.has(environment)) {
          const tag = environment === "enumerate" ? "ol" : "ul";
          outputParts.push(`<${tag}>${splitItems(content.text).map((item) => `<li>${item.label ? `<strong>${renderTexFragment(item.label, context, true)}</strong> ` : ""}${renderTexFragment(item.text, context)}</li>`).join("")}</${tag}>`);
        } else if (environment === "proof" || context.theoremNames[environment] || context.theoremNames[envBase]) {
          const subtitle = group(content.text, 0, "[", "]");
          const title = environment === "proof" ? "Proof" : (context.theoremNames[environment] ?? context.theoremNames[envBase]!);
          outputParts.push(`<section class="${environment === "proof" ? "tex-proof" : "tex-theorem"}"><h4>${escapeHtml(title)}${subtitle ? ` · ${renderTexFragment(subtitle.text, context, true)}` : ""}</h4>${renderTexFragment(subtitle ? content.text.slice(subtitle.end) : content.text, context)}${environment === "proof" ? '<span class="tex-qed" aria-label="end of proof">□</span>' : ""}</section>`);
        } else if (SECTION_ENVS.has(environment)) {
          outputParts.push(`<section class="tex-${escapeHtml(environment)}">${environment === "abstract" ? "<h2>Abstract</h2>" : ""}${renderTexFragment(content.text, context)}</section>`);
        } else if (environment === "tabular" || environment === "tabular*" || environment === "tabularx") {
          outputParts.push(renderTexTabular(content.text, environment !== "tabular", context));
        } else if (CODE_ENVS.has(environment)) {
          let codeBody = content.text;
          let codeLang = "";
          if (environment === "minted") {
            const langArg = group(codeBody, group(codeBody, 0, "[", "]")?.end ?? 0);
            if (langArg) { codeLang = langArg.text.trim(); codeBody = codeBody.slice(langArg.end); }
          } else if (environment === "lstlisting") {
            const optArg = group(codeBody, 0, "[", "]");
            if (optArg) {
              codeLang = /language\s*=\s*([A-Za-z0-9_+-]+)/i.exec(optArg.text)?.[1] ?? "";
              codeBody = codeBody.slice(optArg.end);
            }
          }
          outputParts.push(highlightCodeBlockHtml(codeBody.replace(/^\r?\n/, ""), codeLang));
        } else {
          context.warnings.add(`环境 ${environment} 使用原文展示。`);
          outputParts.push(`<details class="tex-fallback"><summary>TeX 原始环境：${escapeHtml(environment)}</summary><pre>${escapeHtml(source.slice(index, content.end))}</pre></details>`);
        }
        index = content.end; continue;
      }
    }
    const formatTag = INLINE_FORMATS[name];
    if (formatTag && argument) {
      const inner = formatTag === "code" ? escapeHtml(argument.text.replace(/\\([_{}%&#$])/g, "$1")) : renderTexFragment(argument.text, context, true);
      textParts.push(`<${formatTag}>${inner}</${formatTag}>`);
      index = argument.end; continue;
    }
    if (name === "label" && argument) { textParts.push(`<span id="${escapeHtml(labelId(argument.text))}"></span>`); index = argument.end; continue; }
    if (REF_COMMANDS.has(name) && argument) {
      textParts.push(`<a href="#${escapeHtml(labelId(argument.text))}">${name === "eqref" ? `(${escapeHtml(argument.text)})` : escapeHtml(argument.text)}</a>`);
      index = argument.end; continue;
    }
    if (CITE_COMMANDS.has(name) && (argument || optional)) {
      const target = argument ?? group(source, optional!.end);
      if (target) { textParts.push(`<span class="tex-citation">[${escapeHtml(target.text)}]</span>`); index = target.end; continue; }
    }
    if (name === "href" && argument) {
      const caption = group(source, argument.end);
      if (caption) {
        textParts.push(renderSafeAnchor(argument.text, renderTexFragment(caption.text, context, true)));
        index = caption.end; continue;
      }
    }
    if (name === "url" && argument) {
      textParts.push(renderSafeAnchor(argument.text, escapeHtml(argument.text)));
      index = argument.end; continue;
    }
    if (name === "footnote" && argument) { textParts.push(`<small class="tex-footnote"> (${renderTexFragment(argument.text, context, true)})</small>`); index = argument.end; continue; }
    if (name === "text" && argument) { textParts.push(renderTexFragment(argument.text, context, true)); index = argument.end; continue; }
    if (name === "S") { textParts.push("§"); index = end; continue; }
    if (name === "P") { textParts.push("¶"); index = end; continue; }
    if (name === "today") { textParts.push(new Date().toISOString().slice(0, 10)); index = end; continue; }
    if (name === "dots" || name === "ldots") { textParts.push("…"); index = end; continue; }
    if (name === "cdots") { textParts.push("⋯"); index = end; continue; }
    if (name === "LaTeX" || name === "TeX") { textParts.push(name); index = end; continue; }
    if (name === "quad" || name === "qquad") { textParts.push("&emsp;"); index = end; continue; }
    if (IGNORED_TEX_COMMANDS.has(name)) { index = end; continue; }
    if (FLUSH_TEX_COMMANDS.has(name)) { flush(); index = end; continue; }
    if (name === "\\" || name === "newline") { textParts.push("<br>"); index = end; continue; }
    if (/^[_{}%&#$]$/.test(name)) { textParts.push(escapeHtml(name)); index = end; continue; }
    if (TEX_ACCENTS[name]) {
      const targetChar = argument ? argument.text.trim() : source[end];
      if (targetChar && TEX_ACCENTS[name]![targetChar]) {
        textParts.push(TEX_ACCENTS[name]![targetChar]!);
        index = argument ? argument.end : end + 1;
        continue;
      }
    }
    if (SPACE_TEX_COMMANDS.has(name)) { textParts.push(name === "!" ? "" : " "); index = end; continue; }
    // Filesystem, package, and shell commands are always literal text.
    context.warnings.add("部分 TeX 命令以原文保留；本视图不进行完整 TeX 排版。");
    textParts.push(`<code class="tex-unsupported">${escapeHtml(command[0] + (argument ? `{${argument.text}}` : ""))}</code>`);
    index = argument?.end ?? end;
  }
  flush();
  return outputParts.join("");
}

function renderSafeAnchor(urlRaw: string, labelHtml: string): string {
  const url = safeNavigationUrl(urlRaw);
  return url ? `<a href="${escapeHtml(url)}" rel="noreferrer noopener">${labelHtml}</a>` : labelHtml;
}

function createRenderContext(macros: Record<string, string> = {}, theoremNames?: Record<string, string>): RenderContext {
  return {
    warnings: new Set(),
    macros,
    mathCount: 0,
    theoremNames: Object.assign(Object.create(null) as Record<string, string>, theoremNames),
    title: "",
    author: "",
    date: "",
  };
}

export function renderTex(source: string): RenderedMathDocument {
  const cleaned = stripComments(source);
  const context = createRenderContext(readTexMacros(cleaned), defaultTheorems);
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

const PANDOC_RAW_TEX_RE = /`([^`]+)`\{=tex\}/g;
const PANDOC_NESTED_PAREN_RE = /\(\s*((?:[^()\n]|\([^()\n]*\))+)\s*\)/g;
const PANDOC_SIMPLE_VAR_PAREN_RE = /(?<![A-Za-z0-9_\\])\(([A-Za-z](?:[_^](?:\{[^{}]+\}|[A-Za-z0-9]+))?(?:\s*[=<>+-]\s*[A-Za-z0-9_^+\-*/(){}]+)*)\)(?![A-Za-z0-9])/g;

function unwrapPandocTex(s: string): string {
  return s
    .replace(PANDOC_RAW_TEX_RE, "$1")
    .replace(/\\([_^<>])/g, "$1")
    .replace(/(\\left|\\right|\\middle)\s*([{}])/g, "$1\\$2")
    .replace(/\\middle\s*\\\|(?:\\(?=\s|$))?/g, "\\middle|")
    .replace(/\\\|(?=[_*])/g, "|")
    .replace(/([A-Za-z0-9})|])\*(?=(?:\{|\\[a-zA-Z]+|[A-Za-z](?![A-Za-z])))/g, "$1_");
}

function normalizePandocProse(text: string, isPandocDoc: boolean): string {
  if (!isPandocDoc && !text.includes("{=tex}") && !text.includes("\\^") && !text.includes("\\_")) return text;
  let out = text
    .replace(PANDOC_NESTED_PAREN_RE, (full, inner: string) => {
      if (inner.includes("{=tex}")) return `\\(${unwrapPandocTex(inner)}\\)`;
      if (/\\[\^_]/.test(inner) && /^[A-Za-z0-9{}=+\-.,;:\s()\\^_]+$/.test(inner)) {
        return `\\(${unwrapPandocTex(inner)}\\)`;
      }
      return full;
    })
    .replace(PANDOC_RAW_TEX_RE, (_, inner: string) => `\\(${inner}\\)`);
  if (isPandocDoc) {
    out = out.replace(PANDOC_SIMPLE_VAR_PAREN_RE, (_, inner: string) => `\\(${inner}\\)`);
  }
  return out;
}

function normalizePandocRawTex(source: string): string {
  if (
    !source.includes("{=tex}") &&
    !source.includes("\\^") &&
    !source.includes("\\_") &&
    !source.includes("\\\\(") &&
    !source.includes("\\\\[")
  ) return source;
  // Pass 1: outside fenced/inline code, unescape Pandoc double-escaped \( \) \[ \] delimiters
  let prepared = source;
  if (source.includes("\\\\(") || source.includes("\\\\[")) {
    const chunks: string[] = [];
    for (let i = 0; i < source.length;) {
      if ((i === 0 || source[i - 1] === "\n") && (source.startsWith("```", i) || source.startsWith("~~~", i))) {
        const ch = source[i]!;
        let n = 0;
        while (source[i + n] === ch) n++;
        const fence = ch.repeat(n);
        const end = source.indexOf(`\n${fence}`, i + n);
        const stop = end >= 0 ? end + 1 + n : source.length;
        chunks.push(source.slice(i, stop));
        i = stop;
        continue;
      }
      if (source[i] === "`") {
        let n = 1;
        while (source[i + n] === "`") n++;
        const delim = "`".repeat(n);
        const end = source.indexOf(delim, i + n);
        if (end >= 0) {
          chunks.push(source.slice(i, end + n));
          i = end + n;
          continue;
        }
      }
      if (source[i] === "\\" && source[i + 1] === "\\" && "()[]".includes(source[i + 2] || "")) {
        chunks.push("\\" + source[i + 2]);
        i += 3;
        continue;
      }
      chunks.push(source[i]!);
      i++;
    }
    prepared = chunks.join("");
  }
  // Pass 2: token-level scan so mid-line \[ ... \] blocks are unwrapped cleanly without injecting nested \(...\)
  const isPandocDoc = source.includes("{=tex}");
  const out: string[] = [];
  let proseStart = 0;
  const flushProse = (end: number) => {
    if (end <= proseStart) return;
    out.push(normalizePandocProse(prepared.slice(proseStart, end), isPandocDoc));
    proseStart = end;
  };
  for (let i = 0; i < prepared.length;) {
    // Preserve fenced code blocks untouched
    if ((i === 0 || prepared[i - 1] === "\n") && (prepared.startsWith("```", i) || prepared.startsWith("~~~", i))) {
      flushProse(i);
      const ch = prepared[i]!;
      let n = 0;
      while (prepared[i + n] === ch) n++;
      const fence = ch.repeat(n);
      const end = prepared.indexOf(`\n${fence}`, i + n);
      const stop = end >= 0 ? end + 1 + n : prepared.length;
      out.push(prepared.slice(i, stop));
      i = stop;
      proseStart = stop;
      continue;
    }
    const math = mathAt(prepared, i);
    if (math) {
      flushProse(i);
      const raw = prepared.slice(i, math.end);
      if (raw.startsWith("\\[") && raw.endsWith("\\]")) {
        const inner = unwrapPandocTex(raw.slice(2, -2)).replace(/\\([[\]])/g, "$1");
        out.push(`\\[${inner}\\]`);
      } else {
        out.push(raw.includes("{=tex}") ? unwrapPandocTex(raw) : raw);
      }
      i = math.end;
      proseStart = math.end;
      continue;
    }
    i++;
  }
  flushProse(prepared.length);
  return out.join("");
}

export function renderMarkdownMath(source: string): RenderedMathDocument {
  const normalized = normalizePandocRawTex(source);
  const context = createRenderContext();
  let prefix = "VLMATHTOKEN";
  while (normalized.includes(prefix)) prefix += "Q";
  const pieces: Array<{ key: string; html: string; display: boolean }> = [];
  const protectedParts: string[] = [];
  for (let index = 0; index < normalized.length;) {
    // Code fences and inline code retain their dollar signs as source.
    if (normalized[index] === "`" || (normalized[index] === "~" && normalized.startsWith("~~~", index))) {
      const character = normalized[index]!;
      let size = 1;
      while (normalized[index + size] === character) size++;
      const delimiter = character.repeat(size);
      const end = normalized.indexOf(delimiter, index + size);
      if (end >= 0) { protectedParts.push(normalized.slice(index, end + size)); index = end + size; continue; }
    }
    const math = mathAt(normalized, index);
    if (math) {
      const key = `${prefix}${pieces.length}END`;
      pieces.push({ key, html: mathHtml(math.content, math.display, context), display: math.display });
      protectedParts.push(math.display ? `\n\n${key}\n\n` : key);
      index = math.end;
    } else { protectedParts.push(normalized[index]!); index++; }
  }
  let html = markdown.parse(protectedParts.join(""), { async: false }) as string;
  for (const piece of pieces) {
    if (piece.display) html = html.replace(`<p>${piece.key}</p>`, () => piece.html);
    html = html.replaceAll(piece.key, () => piece.html);
  }
  return { html, warnings: [...context.warnings], mathCount: context.mathCount };
}

export function renderInlineMathHtml(text: string): string {
  if (!/[$\\^_]/.test(text)) return escapeHtml(text);
  const renderFormula = (src: string): string => {
    try {
      return katex.renderToString(src, {
        displayMode: false, throwOnError: false, trust: false, strict: "ignore",
        maxExpand: 1000, maxSize: 12, output: "htmlAndMathml",
        macros: DEFAULT_KATEX_MACROS,
      });
    } catch {
      return escapeHtml(src);
    }
  };
  if (text.includes("$") || text.includes("\\(")) {
    const out: string[] = [];
    for (let i = 0; i < text.length;) {
      const m = mathAt(text, i);
      if (m) {
        out.push(renderFormula(m.content));
        i = m.end;
      } else {
        let j = i + 1;
        while (j < text.length && text[j] !== "$" && !(text[j] === "\\" && text[j + 1] === "(")) j++;
        out.push(escapeHtml(text.slice(i, j)));
        i = j;
      }
    }
    return out.join("");
  }
  if (/\.lean\b|\//.test(text) && !text.includes("\\")) return escapeHtml(text);
  const tokenRe = /\\[A-Za-z]+(?:\{[^{}]*\})*|\b[A-Za-z](?:\^\{[^{}]+\}|\^[A-Za-z0-9•*+-]|_\{[^{}]+\}|_[0-9!•*+-])+(?![A-Za-z_])/g;
  const out: string[] = [];
  let last = 0;
  let match: RegExpExecArray | null;
  while ((match = tokenRe.exec(text))) {
    if (match.index > last) out.push(escapeHtml(text.slice(last, match.index)));
    const raw = match[0].replace(/•/g, "\\bullet ");
    out.push(renderFormula(raw));
    last = match.index + match[0].length;
  }
  if (last < text.length) out.push(escapeHtml(text.slice(last)));
  return out.join("");
}

/** Only readable project documents are resolved; the API checks authoritative access. */
export function resolveDocumentLink(href: string, currentPath: string): { path: string; line?: number } | null {
  const safe = safeNavigationUrl(href);
  if (!safe || safe.startsWith("#") || /^(https?:|mailto:)/i.test(safe)) return null;
  if (safe.startsWith("/?")) {
    const qs = new URLSearchParams(safe.slice(2));
    const doc = qs.get("doc")?.trim();
    if (!doc || !/\.(lean|tex|latex|md|markdown|json|toml|yaml|yml|bib|txt|py|sh)$/i.test(doc)) return null;
    const rawLine = Number.parseInt(qs.get("line") || "", 10);
    return { path: doc, ...(Number.isFinite(rawLine) && rawLine > 0 ? { line: rawLine } : {}) };
  }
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

export const TAU = Math.PI * 2;
export const GOLDEN_ANGLE = Math.PI * (3 - Math.sqrt(5));

export function clamp(x: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, x));
}

export function lerp(a: number, b: number, t: number): number {
  return a + (b - a) * t;
}

export function smoothstep(edge0: number, edge1: number, x: number): number {
  if (edge1 <= edge0) return x >= edge1 ? 1 : 0;
  const t = clamp((x - edge0) / (edge1 - edge0), 0, 1);
  return t * t * (3 - 2 * t);
}

export function prefersReducedMotion(): boolean {
  return (
    typeof window !== "undefined" &&
    typeof window.matchMedia === "function" &&
    window.matchMedia("(prefers-reduced-motion: reduce)").matches
  );
}

export function easeOutCubic(t: number): number {
  const u = clamp(t, 0, 1);
  return 1 - (1 - u) * (1 - u) * (1 - u);
}

export function parseHexRgb(c: string): [number, number, number] | null {
  const m = /^#([0-9a-f]{6})$/i.exec(c.trim());
  if (!m) return null;
  const n = parseInt(m[1]!, 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

export function hexAlpha(c: string, a: number): string {
  const rgb = parseHexRgb(c);
  return rgb ? `rgba(${rgb[0]},${rgb[1]},${rgb[2]},${a})` : c;
}

export function rrect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number): void {
  const rr = Math.min(r, w * 0.5, h * 0.5);
  ctx.beginPath();
  ctx.moveTo(x + rr, y);
  ctx.arcTo(x + w, y, x + w, y + h, rr);
  ctx.arcTo(x + w, y + h, x, y + h, rr);
  ctx.arcTo(x, y + h, x, y, rr);
  ctx.arcTo(x, y, x + w, y, rr);
  ctx.closePath();
}
