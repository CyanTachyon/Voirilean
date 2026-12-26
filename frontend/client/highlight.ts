import Prism from "./prismInit";
import "prismjs/components/prism-latex";
import "prismjs/components/prism-yaml";
import "prismjs/components/prism-markdown";
import "prismjs/components/prism-toml";
import "prismjs/components/prism-json";
import "prismjs/components/prism-python";
import "prismjs/components/prism-bash";

export type CodeLanguage = "lean" | "tex" | "markdown" | "toml" | "json" | "yaml" | "python" | "shell" | "plain";

export type HighlightTokenKind =
  | "plain" | "comment" | "doc" | "kw" | "tactic" | "decl"
  | "type" | "str" | "num" | "attr" | "op" | "danger";

export interface HighlightToken {
  kind: HighlightTokenKind;
  text: string;
}

const MAX_HIGHLIGHT_CHARS = 250_000;
const MAX_LINE_CHARS = 4_000;
const HTML_ESCAPES: Record<string, string> = { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" };

export function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (ch) => HTML_ESCAPES[ch]!);
}

const BASE_LANG_MAP: Record<string, CodeLanguage> = {
  lean: "lean", tex: "tex", latex: "tex", bib: "tex", md: "markdown", markdown: "markdown",
  toml: "toml", json: "json", jsonl: "json", yaml: "yaml", yml: "yaml", py: "python",
  sh: "shell", bash: "shell", zsh: "shell",
};
const FENCE_LANG_MAP: Record<string, CodeLanguage> = {
  ...BASE_LANG_MAP, lean4: "lean", bibtex: "tex", jsonc: "json", python: "python", python3: "python", shell: "shell", console: "shell",
};
const EXT_LANG_MAP: Record<string, CodeLanguage> = { ...BASE_LANG_MAP, sty: "tex", cls: "tex" };
const plainLines = (rawLines: string[]): HighlightToken[][] => rawLines.map(text => (text ? [{ kind: "plain", text }] : []));

function normalizeFenceLanguage(lang?: string | null): CodeLanguage {
  return FENCE_LANG_MAP[(lang || "").trim().toLowerCase().split(/[\s,{]/, 1)[0] || ""] ?? "plain";
}

export function detectCodeLanguage(path?: string | null, fallbackKind?: string | null): CodeLanguage {
  const base = (path || "").trim().split("/").pop()?.toLowerCase() || "";
  const dot = base.lastIndexOf(".");
  if (dot > 0) return EXT_LANG_MAP[base.slice(dot + 1)] ?? "plain";
  if (base === "lean-toolchain" || base === "makefile" || base === "dockerfile") return "plain";
  return normalizeFenceLanguage(fallbackKind);
}

function pushToken(out: HighlightToken[], kind: HighlightTokenKind, text: string) {
  if (!text) return;
  const last = out[out.length - 1];
  if (last && last.kind === kind) last.text += text;
  else out.push({ kind, text });
}

// --- Lean 4 tokenizer (arbitrary-depth nested block comments, strings, decls, tactics, danger) ---

const words = (s: string) => new Set(s.split(" "));
const LEAN_DECL_KW = words("theorem lemma def abbrev structure class inductive instance axiom opaque constant example");
const LEAN_DANGER = words("sorry sorryAx admit axiom unsafe native_decide implemented_by");
const LEAN_KW = words(
  "theorem lemma def abbrev structure class inductive instance axiom opaque constant example " +
  "namespace section end open export import public private protected noncomputable partial unsafe mutual " +
  "universe universes variable variables where deriving extending renaming hiding scoped local attribute " +
  "set_option macro macro_rules syntax elab notation infix infixl infixr prefix postfix declare_syntax_cat " +
  "initialize by have let show from suffices calc match with if then else do return for in unless try catch " +
  "finally fun at using nomatch fun_prop termination_by decreasing_by rec",
);
const LEAN_TACTICS = words(
  "intro intros exact apply refine rw rwa erw simp simp_all dsimp simpa ring ring_nf linarith nlinarith " +
  "omega norm_num norm_cast push_cast exact_mod_cast aesop ext funext congr cases rcases obtain induction " +
  "constructor left right use exists contradiction exfalso trivial rfl decide push_neg by_cases by_contra " +
  "specialize revert clear change unfold gcongr positivity polyrith abel group field_simp tauto assumption " +
  "split split_ifs subst injection rename_i generalize filter_upwards measurability continuity " +
  "differentiability linear_combination nontriviality fin_cases interval_cases ac_rfl symm trans",
);
const LEAN_TYPES = words(
  "Prop Type Sort Nat Int Rat Real Complex Bool String Char Unit PUnit Empty PEmpty Option List Array Fin " +
  "Set Finset Multiset Fintype Subtype Sigma PSigma Prod Sum True False And Or Not Iff Eq NEq Decidable " +
  "Inhabited Nonempty ENNReal NNReal ZMod Polynomial MvPolynomial Matrix Measure Filter Topology Module " +
  "LinearMap RingHom AlgHom AddCommGroup CommRing Field ℕ ℤ ℚ ℝ ℂ",
);
const LEAN_UNICODE_TYPES = words("ℕ ℤ ℚ ℝ ℂ");
const LEAN_UNICODE_OPS = words("→ ← ↔ ↦ ∀ ∃ λ ≤ ≥ ≠ ∈ ∉ ⊆ ⊂ ⊇ ⊃ ∪ ∩ × ⊗ ⊕ ∧ ∨ ¬ ⊢ ⟨ ⟩ ⁻¹ ∘ ∑ ∏ ∫ ∂ ∞ ≈ ≡ ∣ ∤");
const LEAN_TWO_OPS = words(":= -> <- => <= >= != |> <| ++ ::");

interface LeanState {
  blockDepth: number;
  blockIsDoc: boolean;
  inString: boolean;
  expectDeclName: boolean;
}

function scanBlock(line: string, pos: number, state: LeanState): number {
  while (pos < line.length && state.blockDepth > 0) {
    if (line[pos] === "/" && line[pos + 1] === "-") { state.blockDepth++; pos += 2; }
    else if (line[pos] === "-" && line[pos + 1] === "/") { state.blockDepth--; pos += 2; }
    else pos++;
  }
  return pos;
}

function scanStr(line: string, pos: number, state: LeanState): number {
  while (pos < line.length) {
    if (line[pos] === "\\" && pos + 1 < line.length) pos += 2;
    else if (line[pos] === '"') { state.inString = false; return pos + 1; }
    else pos++;
  }
  state.inString = true;
  return pos;
}

function pushDocWithBackticks(out: HighlightToken[], text: string) {
  let i = 0;
  while (i < text.length) {
    const start = text.indexOf("`", i);
    if (start < 0) { pushToken(out, "doc", text.slice(i)); break; }
    const end = text.indexOf("`", start + 1);
    if (end < 0) { pushToken(out, "doc", text.slice(i)); break; }
    if (start > i) pushToken(out, "doc", text.slice(i, start));
    pushToken(out, "type", text.slice(start, end + 1));
    i = end + 1;
  }
}

function tokenizeLeanLine(line: string, state: LeanState): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  while (pos < n) {
    if (state.blockDepth > 0) {
      const end = scanBlock(line, pos, state);
      const chunk = line.slice(pos, end);
      if (state.blockIsDoc) pushDocWithBackticks(tokens, chunk);
      else pushToken(tokens, "comment", chunk);
      pos = end;
      continue;
    }
    if (state.inString) {
      const end = scanStr(line, pos, state);
      pushToken(tokens, "str", line.slice(pos, end));
      pos = end;
      continue;
    }
    const ch = line[pos]!;
    if (ch === " " || ch === "\t" || ch === "\r") {
      const start = pos;
      while (pos < n && (line[pos] === " " || line[pos] === "\t" || line[pos] === "\r")) pos++;
      pushToken(tokens, "plain", line.slice(start, pos));
      continue;
    }
    if (ch === "-" && line[pos + 1] === "-") { pushToken(tokens, "comment", line.slice(pos)); break; }
    if (ch === "/" && line[pos + 1] === "-") {
      state.blockIsDoc = line[pos + 2] === "-" || line[pos + 2] === "!";
      state.blockDepth = 1;
      const end = scanBlock(line, pos + 2, state);
      const chunk = line.slice(pos, end);
      if (state.blockIsDoc) pushDocWithBackticks(tokens, chunk);
      else pushToken(tokens, "comment", chunk);
      pos = end;
      continue;
    }
    if (ch === "@" && line[pos + 1] === "[") {
      const start = pos;
      for (let d = 0; pos < n; pos++) {
        if (line[pos] === "[") d++;
        else if (line[pos] === "]" && --d <= 0) { pos++; break; }
      }
      pushToken(tokens, "attr", line.slice(start, pos));
      continue;
    }
    if (ch === "r" && line[pos + 1] === "#") {
      let j = pos + 1;
      while (j < n && line[j] === "#") j++;
      if (line[j] === '"') {
        const close = '"' + "#".repeat(j - pos - 1);
        const idx = line.indexOf(close, j + 1);
        const end = idx >= 0 ? idx + close.length : n;
        pushToken(tokens, "str", line.slice(pos, end));
        pos = end;
        continue;
      }
    }
    if (((ch === "s" || ch === "f" || ch === "m") && line[pos + 1] === "!" && line[pos + 2] === '"') || ch === '"') {
      const end = scanStr(line, pos + (ch === '"' ? 1 : 3), state);
      pushToken(tokens, "str", line.slice(pos, end));
      pos = end;
      continue;
    }
    if (ch === "'" && (pos === 0 || !/[A-Za-z0-9_'.?!]/.test(line[pos - 1]!))) {
      const m = /^'(?:\\(?:x[0-9a-fA-F]{2}|u[0-9a-fA-F]{4}|.)|[^'\\])'/.exec(line.slice(pos));
      if (m) { pushToken(tokens, "str", m[0]); pos += m[0].length; continue; }
    }
    if (ch === "«") {
      const close = line.indexOf("»", pos + 1);
      const end = close >= 0 ? close + 1 : n;
      pushToken(tokens, state.expectDeclName ? "decl" : "plain", line.slice(pos, end));
      state.expectDeclName = false;
      pos = end;
      continue;
    }
    if (ch === "#" && pos + 1 < n && /[A-Za-z_]/.test(line[pos + 1]!)) {
      const start = pos++;
      while (pos < n && /[A-Za-z0-9_]/.test(line[pos]!)) pos++;
      pushToken(tokens, "attr", line.slice(start, pos));
      state.expectDeclName = false;
      continue;
    }
    if (ch >= "0" && ch <= "9") {
      const m = /^(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|0[oO][0-7_]+|[0-9][0-9_]*(?:\.[0-9_]+)?(?:[eE][+-]?[0-9_]+)?)/.exec(line.slice(pos));
      if (m) { pushToken(tokens, "num", m[0]); pos += m[0].length; state.expectDeclName = false; continue; }
    }
    if (/[A-Za-z_]/.test(ch)) {
      const start = pos++;
      while (pos < n && /[A-Za-z0-9_'.?!]/.test(line[pos]!)) pos++;
      const w = line.slice(start, pos);
      if (LEAN_DANGER.has(w)) { pushToken(tokens, "danger", w); state.expectDeclName = w === "axiom"; }
      else if (state.expectDeclName && !LEAN_KW.has(w)) { pushToken(tokens, "decl", w); state.expectDeclName = false; }
      else if (LEAN_DECL_KW.has(w)) { pushToken(tokens, "kw", w); state.expectDeclName = w !== "example"; }
      else if (LEAN_KW.has(w)) { pushToken(tokens, "kw", w); if (w === "namespace" || w === "section" || w === "end") state.expectDeclName = false; }
      else { pushToken(tokens, LEAN_TACTICS.has(w) ? "tactic" : LEAN_TYPES.has(w) ? "type" : "plain", w); state.expectDeclName = false; }
      continue;
    }
    if (LEAN_UNICODE_TYPES.has(ch)) { pushToken(tokens, "type", ch); pos++; continue; }
    if (LEAN_UNICODE_OPS.has(ch)) { pushToken(tokens, "op", ch); pos++; continue; }
    const two = line.slice(pos, pos + 2);
    if (LEAN_TWO_OPS.has(two)) { pushToken(tokens, "op", two); if (two === ":=") state.expectDeclName = false; pos += 2; continue; }
    if (ch === ":") state.expectDeclName = false;
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- PrismJS delegation for TeX, Markdown, TOML, JSON, YAML, Python, Shell ---

const PRISM_GRAMMAR: Partial<Record<CodeLanguage, string>> = {
  tex: "latex", markdown: "markdown", toml: "toml", json: "json", yaml: "yaml", python: "python", shell: "bash",
};
const PRISM_KIND_MAP: Record<string, HighlightTokenKind> = {
  comment: "comment", prolog: "comment", doctype: "comment", cdata: "comment", blockquote: "comment",
  keyword: "kw", boolean: "kw", important: "kw", atrule: "kw", title: "kw", bold: "kw",
  function: "decl", selector: "decl", macro: "decl", command: "decl",
  property: "type", table: "type", key: "type", "class-name": "type", builtin: "type", namespace: "type",
  string: "str", char: "str", url: "str", "attr-value": "str", regex: "str",
  number: "num", datetime: "num",
  decorator: "attr", annotation: "attr", tag: "attr", "attr-name": "attr", variable: "attr", environment: "attr",
  operator: "op", punctuation: "op",
};

function mapPrismKind(tok: Prism.Token, inherited: HighlightTokenKind): HighlightTokenKind {
  if (PRISM_KIND_MAP[tok.type]) return PRISM_KIND_MAP[tok.type]!;
  for (const alias of tok.alias ? (Array.isArray(tok.alias) ? tok.alias : [tok.alias]) : []) {
    if (PRISM_KIND_MAP[alias]) return PRISM_KIND_MAP[alias]!;
  }
  return inherited;
}

function tokenizeWithPrism(content: string, rawLines: string[], grammarName: string): HighlightToken[][] {
  const grammar = Prism.languages[grammarName];
  if (!grammar) return plainLines(rawLines);
  const oversized = new Set<number>();
  for (let i = 0; i < rawLines.length; i++) if (rawLines[i]!.length > MAX_LINE_CHARS) oversized.add(i);
  const input = oversized.size === 0 ? content : rawLines.map((l, i) => (oversized.has(i) ? "" : l)).join("\n");
  const lines: HighlightToken[][] = [[]];
  const visit = (stream: Prism.TokenStream, kind: HighlightTokenKind) => {
    if (typeof stream === "string") {
      const parts = stream.split("\n");
      if (parts[0]) pushToken(lines[lines.length - 1]!, kind, parts[0]);
      for (let i = 1; i < parts.length; i++) {
        const next: HighlightToken[] = [];
        if (parts[i]) pushToken(next, kind, parts[i]!);
        lines.push(next);
      }
    } else if (Array.isArray(stream)) {
      for (const item of stream) visit(item, kind);
    } else {
      visit(stream.content, mapPrismKind(stream, kind));
    }
  };
  visit(Prism.tokenize(input, grammar), "plain");
  for (const idx of oversized) lines[idx] = [{ kind: "plain", text: rawLines[idx]! }];
  return lines;
}

export function tokenizeCodeLines(content: string, language: CodeLanguage): HighlightToken[][] {
  const rawLines = content.split("\n");
  if (language === "plain" || content.length > MAX_HIGHLIGHT_CHARS) return plainLines(rawLines);
  if (language === "lean") {
    const state: LeanState = { blockDepth: 0, blockIsDoc: false, inString: false, expectDeclName: false };
    return rawLines.map((line) => (!line ? [] : line.length > MAX_LINE_CHARS ? [{ kind: "plain", text: line }] : tokenizeLeanLine(line, state)));
  }
  const grammarName = PRISM_GRAMMAR[language];
  return grammarName ? tokenizeWithPrism(content, rawLines, grammarName) : plainLines(rawLines);
}

export function highlightCodeBlockHtml(content: string, lang?: string | null): string {
  const normalized = normalizeFenceLanguage(lang);
  const body = tokenizeCodeLines(content, normalized)
    .map((tokens) => tokens.map((t) => (t.kind === "plain" ? escapeHtml(t.text) : `<span class="hl-${t.kind}">${escapeHtml(t.text)}</span>`)).join(""))
    .join("\n");
  return `<pre class="hl-code-block"><code${normalized !== "plain" ? ` class="language-${normalized}"` : ""}>${body}</code></pre>`;
}
