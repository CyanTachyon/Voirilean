export type CodeLanguage =
  | "lean"
  | "tex"
  | "markdown"
  | "toml"
  | "json"
  | "yaml"
  | "python"
  | "shell"
  | "plain";

export type HighlightTokenKind =
  | "plain"
  | "comment"
  | "doc"
  | "kw"
  | "tactic"
  | "decl"
  | "type"
  | "str"
  | "num"
  | "attr"
  | "op"
  | "danger";

export interface HighlightToken {
  kind: HighlightTokenKind;
  text: string;
}

const MAX_HIGHLIGHT_CHARS = 250_000;
const MAX_LINE_CHARS = 4_000;

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (ch) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    '"': "&quot;",
    "'": "&#39;",
  })[ch]!);
}

export function normalizeFenceLanguage(lang?: string | null): CodeLanguage {
  const raw = (lang || "").trim().toLowerCase().split(/[\s,{]/, 1)[0] || "";
  switch (raw) {
    case "lean":
    case "lean4":
      return "lean";
    case "tex":
    case "latex":
    case "bib":
    case "bibtex":
      return "tex";
    case "md":
    case "markdown":
      return "markdown";
    case "toml":
      return "toml";
    case "json":
    case "jsonc":
    case "jsonl":
      return "json";
    case "yaml":
    case "yml":
      return "yaml";
    case "py":
    case "python":
    case "python3":
      return "python";
    case "sh":
    case "bash":
    case "zsh":
    case "shell":
    case "console":
      return "shell";
    default:
      return "plain";
  }
}

export function detectCodeLanguage(path?: string | null, fallbackKind?: string | null): CodeLanguage {
  const clean = (path || "").trim();
  const base = clean.split("/").pop()?.toLowerCase() || "";
  const dot = base.lastIndexOf(".");
  if (dot > 0) {
    const ext = base.slice(dot + 1);
    switch (ext) {
      case "lean":
        return "lean";
      case "tex":
      case "latex":
      case "sty":
      case "cls":
      case "bib":
        return "tex";
      case "md":
      case "markdown":
        return "markdown";
      case "toml":
        return "toml";
      case "json":
      case "jsonl":
        return "json";
      case "yaml":
      case "yml":
        return "yaml";
      case "py":
        return "python";
      case "sh":
      case "bash":
      case "zsh":
        return "shell";
      default:
        return "plain";
    }
  }
  if (base === "lean-toolchain" || base === "makefile" || base === "dockerfile") {
    return "plain";
  }
  return normalizeFenceLanguage(fallbackKind);
}

function pushToken(out: HighlightToken[], kind: HighlightTokenKind, text: string) {
  if (!text) return;
  const last = out[out.length - 1];
  if (last && last.kind === kind) {
    last.text += text;
  } else {
    out.push({ kind, text });
  }
}

function isIdentStart(ch: string): boolean {
  return /[A-Za-z_]/.test(ch);
}

function isLeanIdentChar(ch: string): boolean {
  return /[A-Za-z0-9_'.?!]/.test(ch);
}

function isWordChar(ch: string): boolean {
  return /[A-Za-z0-9_]/.test(ch);
}

// --- Lean 4 tokenizer (cross-line nested block comments & strings) ---

const LEAN_DECL_KEYWORDS = new Set([
  "theorem", "lemma", "def", "abbrev", "structure", "class", "inductive",
  "instance", "axiom", "opaque", "constant", "example",
]);

const LEAN_KEYWORDS = new Set([
  ...LEAN_DECL_KEYWORDS,
  "namespace", "section", "end", "open", "export", "import", "public",
  "private", "protected", "noncomputable", "partial", "unsafe", "mutual",
  "universe", "universes", "variable", "variables", "where", "deriving",
  "extending", "renaming", "hiding", "scoped", "local", "attribute", "set_option",
  "macro", "macro_rules", "syntax", "elab", "notation", "infix", "infixl",
  "infixr", "prefix", "postfix", "declare_syntax_cat", "initialize",
  "by", "have", "let", "show", "from", "suffices", "calc", "match", "with",
  "if", "then", "else", "do", "return", "for", "in", "unless", "try", "catch",
  "finally", "fun", "at", "using", "nomatch", "fun_prop", "termination_by",
  "decreasing_by", "mutual", "rec",
]);

const LEAN_DANGER = new Set([
  "sorry", "admit", "sorryAx", "native_decide", "implemented_by",
]);

const LEAN_TACTICS = new Set([
  "intro", "intros", "exact", "apply", "refine", "rw", "rwa", "erw", "simp",
  "simp_all", "dsimp", "simpa", "ring", "ring_nf", "linarith", "nlinarith",
  "omega", "norm_num", "norm_cast", "push_cast", "exact_mod_cast", "aesop",
  "ext", "funext", "congr", "cases", "rcases", "obtain", "induction",
  "constructor", "left", "right", "use", "exists", "contradiction", "exfalso",
  "trivial", "rfl", "decide", "push_neg", "by_cases", "by_contra", "specialize",
  "revert", "clear", "change", "unfold", "gcongr", "positivity", "polyrith",
  "abel", "group", "field_simp", "tauto", "assumption", "split", "split_ifs",
  "subst", "injection", "rename_i", "generalize", "filter_upwards", "measurability",
  "continuity", "differentiability", "fun_prop", "linear_combination", "nontriviality",
  "fin_cases", "interval_cases", "decide", "ac_rfl", "symm", "trans", "calc",
]);

const LEAN_TYPES = new Set([
  "Prop", "Type", "Sort", "Nat", "Int", "Rat", "Real", "Complex", "Bool",
  "String", "Char", "Unit", "PUnit", "Empty", "PEmpty", "Option", "List",
  "Array", "Fin", "Set", "Finset", "Multiset", "Fintype", "Subtype", "Sigma",
  "PSigma", "Prod", "Sum", "True", "False", "And", "Or", "Not", "Iff", "Eq",
  "NEq", "Decidable", "Inhabited", "Nonempty", "ENNReal", "NNReal", "ZMod",
  "Polynomial", "MvPolynomial", "Matrix", "Measure", "Filter", "Topology",
  "Module", "LinearMap", "RingHom", "AlgHom", "AddCommGroup", "CommRing", "Field",
  "ℕ", "ℤ", "ℚ", "ℝ", "ℂ",
]);

const LEAN_UNICODE_TYPES = new Set(["ℕ", "ℤ", "ℚ", "ℝ", "ℂ"]);
const LEAN_UNICODE_OPS = new Set([
  "→", "←", "↔", "↦", "∀", "∃", "λ", "≤", "≥", "≠", "∈", "∉", "⊆", "⊂",
  "⊇", "⊃", "∪", "∩", "×", "⊗", "⊕", "∧", "∨", "¬", "⊢", "⟨", "⟩", "⁻¹",
  "∘", "∑", "∏", "∫", "∂", "∞", "≈", "≡", "∣", "∤",
]);

interface LeanState {
  blockDepth: number;
  blockIsDoc: boolean;
  inString: boolean;
  expectDeclName: boolean;
}

function tokenizeLeanLine(line: string, state: LeanState): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  while (pos < n) {
    if (state.blockDepth > 0) {
      const start = pos;
      const kind: HighlightTokenKind = state.blockIsDoc ? "doc" : "comment";
      while (pos < n && state.blockDepth > 0) {
        if (line[pos] === "/" && line[pos + 1] === "-") {
          state.blockDepth++;
          pos += 2;
        } else if (line[pos] === "-" && line[pos + 1] === "/") {
          state.blockDepth--;
          pos += 2;
        } else {
          pos++;
        }
      }
      pushToken(tokens, kind, line.slice(start, pos));
      continue;
    }

    if (state.inString) {
      const start = pos;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) {
          pos += 2;
        } else if (line[pos] === '"') {
          pos++;
          state.inString = false;
          break;
        } else {
          pos++;
        }
      }
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }

    const ch = line[pos]!;

    // Whitespace
    if (ch === " " || ch === "\t" || ch === "\r") {
      const start = pos;
      while (pos < n && (line[pos] === " " || line[pos] === "\t" || line[pos] === "\r")) pos++;
      pushToken(tokens, "plain", line.slice(start, pos));
      continue;
    }

    // Line comment --
    if (ch === "-" && line[pos + 1] === "-") {
      pushToken(tokens, "comment", line.slice(pos));
      pos = n;
      continue;
    }

    // Nested block comment /- or docstring /-- or /-!
    if (ch === "/" && line[pos + 1] === "-") {
      state.blockIsDoc = line[pos + 2] === "-" || line[pos + 2] === "!";
      state.blockDepth = 1;
      const start = pos;
      pos += 2;
      while (pos < n && state.blockDepth > 0) {
        if (line[pos] === "/" && line[pos + 1] === "-") {
          state.blockDepth++;
          pos += 2;
        } else if (line[pos] === "-" && line[pos + 1] === "/") {
          state.blockDepth--;
          pos += 2;
        } else {
          pos++;
        }
      }
      pushToken(tokens, state.blockIsDoc ? "doc" : "comment", line.slice(start, pos));
      continue;
    }

    // Attributes @[...]
    if (ch === "@" && line[pos + 1] === "[") {
      const start = pos;
      let depth = 0;
      while (pos < n) {
        if (line[pos] === "[") depth++;
        else if (line[pos] === "]") {
          depth--;
          pos++;
          if (depth <= 0) break;
          continue;
        }
        pos++;
      }
      pushToken(tokens, "attr", line.slice(start, pos));
      continue;
    }

    // Raw string literal r#"..."#
    if (ch === "r" && line[pos + 1] === "#") {
      let hashes = 0;
      let j = pos + 1;
      while (j < n && line[j] === "#") { hashes++; j++; }
      if (line[j] === '"') {
        const closeMarker = '"' + "#".repeat(hashes);
        const closeIdx = line.indexOf(closeMarker, j + 1);
        const end = closeIdx >= 0 ? closeIdx + closeMarker.length : n;
        pushToken(tokens, "str", line.slice(pos, end));
        pos = end;
        continue;
      }
    }

    // Interpolated string s!"...", f!"...", m!"..."
    if ((ch === "s" || ch === "f" || ch === "m") && line[pos + 1] === "!" && line[pos + 2] === '"') {
      const start = pos;
      pos += 3;
      let closed = false;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === '"') { pos++; closed = true; break; }
        else pos++;
      }
      if (!closed) state.inString = true;
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }

    // Standard string literal "..."
    if (ch === '"') {
      const start = pos;
      pos++;
      let closed = false;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === '"') { pos++; closed = true; break; }
        else pos++;
      }
      if (!closed) state.inString = true;
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }

    // Char literal 'a' or '\n' (avoid confusing with prime identifier suffix)
    if (ch === "'" && (pos === 0 || !isLeanIdentChar(line[pos - 1]!))) {
      const charMatch = /^'(?:\\(?:x[0-9a-fA-F]{2}|u[0-9a-fA-F]{4}|.)|[^'\\])'/.exec(line.slice(pos));
      if (charMatch) {
        pushToken(tokens, "str", charMatch[0]);
        pos += charMatch[0].length;
        continue;
      }
    }

    // Guillemet escaped identifier «...»
    if (ch === "«") {
      const close = line.indexOf("»", pos + 1);
      const end = close >= 0 ? close + 1 : n;
      pushToken(tokens, state.expectDeclName ? "decl" : "plain", line.slice(pos, end));
      state.expectDeclName = false;
      pos = end;
      continue;
    }

    // Lean command #check / #eval / #print / #reduce
    if (ch === "#" && pos + 1 < n && isIdentStart(line[pos + 1]!)) {
      const start = pos;
      pos++;
      while (pos < n && isWordChar(line[pos]!)) pos++;
      pushToken(tokens, "attr", line.slice(start, pos));
      state.expectDeclName = false;
      continue;
    }

    // Numbers
    if (/[0-9]/.test(ch)) {
      const numMatch = /^(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|0[oO][0-7_]+|[0-9][0-9_]*(?:\.[0-9_]+)?(?:[eE][+-]?[0-9_]+)?)/.exec(line.slice(pos));
      if (numMatch) {
        pushToken(tokens, "num", numMatch[0]);
        pos += numMatch[0].length;
        state.expectDeclName = false;
        continue;
      }
    }

    // Identifiers & keywords
    if (isIdentStart(ch)) {
      const start = pos;
      pos++;
      while (pos < n && isLeanIdentChar(line[pos]!)) pos++;
      const word = line.slice(start, pos);
      const rootWord = word.includes(".") ? word : word;

      if (LEAN_DANGER.has(word)) {
        pushToken(tokens, "danger", word);
        state.expectDeclName = false;
      } else if (state.expectDeclName && !LEAN_KEYWORDS.has(word)) {
        pushToken(tokens, "decl", word);
        state.expectDeclName = false;
      } else if (LEAN_DECL_KEYWORDS.has(word)) {
        pushToken(tokens, "kw", word);
        state.expectDeclName = word !== "example";
      } else if (LEAN_KEYWORDS.has(word)) {
        pushToken(tokens, "kw", word);
        if (word === "namespace" || word === "section" || word === "end") {
          state.expectDeclName = false;
        }
      } else if (LEAN_TACTICS.has(word)) {
        pushToken(tokens, "tactic", word);
        state.expectDeclName = false;
      } else if (LEAN_TYPES.has(rootWord)) {
        pushToken(tokens, "type", word);
        state.expectDeclName = false;
      } else {
        pushToken(tokens, "plain", word);
        state.expectDeclName = false;
      }
      continue;
    }

    // Unicode math types & operators
    if (LEAN_UNICODE_TYPES.has(ch)) {
      pushToken(tokens, "type", ch);
      pos++;
      continue;
    }
    if (LEAN_UNICODE_OPS.has(ch)) {
      pushToken(tokens, "op", ch);
      pos++;
      continue;
    }

    // Multi-char ASCII operators
    const two = line.slice(pos, pos + 2);
    if (two === ":=" || two === "->" || two === "<-" || two === "=>" || two === "<=" || two === ">=" || two === "!=" || two === "|>" || two === "<|" || two === "++" || two === "::") {
      pushToken(tokens, "op", two);
      if (two === ":=") state.expectDeclName = false;
      pos += 2;
      continue;
    }

    if (ch === ":" || ch === "(" || ch === "{" || ch === "[") {
      if (ch === ":") state.expectDeclName = false;
    }

    pushToken(tokens, "plain", ch);
    pos++;
  }

  return tokens;
}

// --- TeX / LaTeX / BibTeX tokenizer ---

const TEX_STRUCT_COMMANDS = new Set([
  "documentclass", "usepackage", "chapter", "section", "subsection", "subsubsection",
  "paragraph", "subparagraph", "title", "author", "date", "maketitle",
  "newcommand", "renewcommand", "providecommand", "DeclareMathOperator", "newtheorem",
  "label", "ref", "eqref", "autoref", "cite", "citep", "citet",
]);

interface TexState {
  inDisplayMath: boolean;
}

function tokenizeTexLine(line: string, state: TexState): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  while (pos < n) {
    const ch = line[pos]!;

    // Comment % (not escaped)
    if (ch === "%") {
      pushToken(tokens, "comment", line.slice(pos));
      pos = n;
      continue;
    }

    // Display math $$ or \[ / \]
    if (ch === "$" && line[pos + 1] === "$") {
      state.inDisplayMath = !state.inDisplayMath;
      pushToken(tokens, "op", "$$");
      pos += 2;
      continue;
    }
    if (ch === "\\" && (line[pos + 1] === "[" || line[pos + 1] === "]")) {
      state.inDisplayMath = line[pos + 1] === "[";
      pushToken(tokens, "op", line.slice(pos, pos + 2));
      pos += 2;
      continue;
    }

    // Inline math $...$
    if (!state.inDisplayMath && ch === "$") {
      const start = pos;
      pos++;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === "$") { pos++; break; }
        else pos++;
      }
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }

    // Commands \foo or \begin{env}
    if (ch === "\\") {
      if (pos + 1 < n && /[A-Za-z]/.test(line[pos + 1]!)) {
        const start = pos;
        pos++;
        while (pos < n && /[A-Za-z]/.test(line[pos]!)) pos++;
        if (line[pos] === "*") pos++;
        const full = line.slice(start, pos);
        const cmdName = full.slice(1).replace(/\*$/, "");
        if (cmdName === "begin" || cmdName === "end") {
          pushToken(tokens, "tactic", full);
          if (line[pos] === "{") {
            const close = line.indexOf("}", pos + 1);
            if (close > pos) {
              pushToken(tokens, "op", "{");
              pushToken(tokens, "decl", line.slice(pos + 1, close));
              pushToken(tokens, "op", "}");
              pos = close + 1;
            }
          }
        } else if (TEX_STRUCT_COMMANDS.has(cmdName)) {
          pushToken(tokens, "decl", full);
        } else {
          pushToken(tokens, state.inDisplayMath ? "type" : "attr", full);
        }
        continue;
      }
      const end = Math.min(n, pos + 2);
      pushToken(tokens, "attr", line.slice(pos, end));
      pos = end;
      continue;
    }

    // BibTeX @article / @book
    if (ch === "@" && pos + 1 < n && /[A-Za-z]/.test(line[pos + 1]!)) {
      const start = pos;
      pos++;
      while (pos < n && /[A-Za-z]/.test(line[pos]!)) pos++;
      pushToken(tokens, "kw", line.slice(start, pos));
      continue;
    }

    if (ch === "{" || ch === "}" || ch === "[" || ch === "]" || ch === "&") {
      pushToken(tokens, "op", ch);
      pos++;
      continue;
    }

    const start = pos;
    pos++;
    while (
      pos < n &&
      line[pos] !== "%" &&
      line[pos] !== "$" &&
      line[pos] !== "\\" &&
      line[pos] !== "{" &&
      line[pos] !== "}" &&
      line[pos] !== "[" &&
      line[pos] !== "]" &&
      line[pos] !== "&" &&
      line[pos] !== "@"
    ) {
      pos++;
    }
    pushToken(tokens, state.inDisplayMath ? "str" : "plain", line.slice(start, pos));
  }

  return tokens;
}

// --- JSON tokenizer ---

function tokenizeJsonLine(line: string): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  while (pos < n) {
    const ch = line[pos]!;
    if (ch === '"') {
      const start = pos;
      pos++;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === '"') { pos++; break; }
        else pos++;
      }
      let look = pos;
      while (look < n && (line[look] === " " || line[look] === "\t")) look++;
      const isKey = line[look] === ":";
      pushToken(tokens, isKey ? "type" : "str", line.slice(start, pos));
      continue;
    }
    if (/[0-9-]/.test(ch)) {
      const m = /^-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/.exec(line.slice(pos));
      if (m) {
        pushToken(tokens, "num", m[0]);
        pos += m[0].length;
        continue;
      }
    }
    if (isIdentStart(ch)) {
      const m = /^(?:true|false|null)\b/.exec(line.slice(pos));
      if (m) {
        pushToken(tokens, "kw", m[0]);
        pos += m[0].length;
        continue;
      }
    }
    if ("{}[]:,".includes(ch)) {
      pushToken(tokens, "op", ch);
      pos++;
      continue;
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- TOML tokenizer (with cross-line triple-quoted strings) ---

interface TripleStringState {
  quote: '"""' | "'''" | null;
}

function tokenizeTomlLine(line: string, state: TripleStringState): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  while (pos < n) {
    if (state.quote) {
      const idx = line.indexOf(state.quote, pos);
      if (idx >= 0) {
        pushToken(tokens, "str", line.slice(pos, idx + 3));
        pos = idx + 3;
        state.quote = null;
      } else {
        pushToken(tokens, "str", line.slice(pos));
        pos = n;
      }
      continue;
    }

    const ch = line[pos]!;
    if (ch === " " || ch === "\t") {
      const start = pos;
      while (pos < n && (line[pos] === " " || line[pos] === "\t")) pos++;
      pushToken(tokens, "plain", line.slice(start, pos));
      continue;
    }
    if (ch === "#") {
      pushToken(tokens, "comment", line.slice(pos));
      pos = n;
      continue;
    }
    // Table header [[...]] or [...]
    if (pos === 0 || line.slice(0, pos).trim() === "") {
      if (ch === "[") {
        const m = /^\[\[?[^\]]+\]?\]/.exec(line.slice(pos));
        if (m) {
          pushToken(tokens, "decl", m[0]);
          pos += m[0].length;
          continue;
        }
      }
    }
    if (line.startsWith('"""', pos) || line.startsWith("'''", pos)) {
      const q = line.slice(pos, pos + 3) as '"""' | "'''";
      const end = line.indexOf(q, pos + 3);
      if (end >= 0) {
        pushToken(tokens, "str", line.slice(pos, end + 3));
        pos = end + 3;
      } else {
        pushToken(tokens, "str", line.slice(pos));
        state.quote = q;
        pos = n;
      }
      continue;
    }
    if (ch === '"' || ch === "'") {
      const start = pos;
      pos++;
      while (pos < n) {
        if (ch === '"' && line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === ch) { pos++; break; }
        else pos++;
      }
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }
    // Key before =
    if (/[A-Za-z0-9_-]/.test(ch)) {
      const keyMatch = /^([A-Za-z0-9_.-]+)(\s*=)/.exec(line.slice(pos));
      if (keyMatch && (pos === 0 || line.slice(0, pos).trim() === "" || line[pos - 1] === "{" || line[pos - 1] === ",")) {
        pushToken(tokens, "type", keyMatch[1]!);
        pos += keyMatch[1]!.length;
        continue;
      }
    }
    const boolMatch = /^(?:true|false)\b/.exec(line.slice(pos));
    if (boolMatch && (pos === 0 || !isWordChar(line[pos - 1]!))) {
      pushToken(tokens, "kw", boolMatch[0]);
      pos += boolMatch[0].length;
      continue;
    }
    if (/[0-9]/.test(ch)) {
      const numMatch = /^(?:0x[0-9a-fA-F_]+|[0-9][0-9_]*(?:\.[0-9_]+)?)/.exec(line.slice(pos));
      if (numMatch) {
        pushToken(tokens, "num", numMatch[0]);
        pos += numMatch[0].length;
        continue;
      }
    }
    if ("={}[].,".includes(ch)) {
      pushToken(tokens, "op", ch);
      pos++;
      continue;
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- YAML tokenizer ---

function tokenizeYamlLine(line: string): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const trimmed = line.trimStart();
  if (trimmed.startsWith("#")) {
    pushToken(tokens, "comment", line);
    return tokens;
  }
  const keyMatch = /^(\s*(?:-\s+)?)([A-Za-z0-9_.-]+)(\s*:)(.*)$/.exec(line);
  if (keyMatch) {
    pushToken(tokens, "plain", keyMatch[1]!);
    pushToken(tokens, "type", keyMatch[2]!);
    pushToken(tokens, "op", keyMatch[3]!);
    const rest = keyMatch[4]!;
    if (rest) tokens.push(...tokenizeYamlValue(rest));
    return tokens;
  }
  return tokenizeYamlValue(line);
}

function tokenizeYamlValue(value: string): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = value.length;
  let pos = 0;
  while (pos < n) {
    const ch = value[pos]!;
    if (ch === "#" && (pos === 0 || value[pos - 1] === " " || value[pos - 1] === "\t")) {
      pushToken(tokens, "comment", value.slice(pos));
      pos = n;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const start = pos;
      pos++;
      while (pos < n) {
        if (ch === '"' && value[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (value[pos] === ch) { pos++; break; }
        else pos++;
      }
      pushToken(tokens, "str", value.slice(start, pos));
      continue;
    }
    const kwMatch = /^(?:true|false|null|~)\b/.exec(value.slice(pos));
    if (kwMatch && (pos === 0 || !isWordChar(value[pos - 1]!))) {
      pushToken(tokens, "kw", kwMatch[0]);
      pos += kwMatch[0].length;
      continue;
    }
    if (/[0-9-]/.test(ch) && (pos === 0 || " \t[{,:".includes(value[pos - 1]!))) {
      const numMatch = /^-?[0-9]+(?:\.[0-9]+)?(?=$|[\s,\]}])/.exec(value.slice(pos));
      if (numMatch) {
        pushToken(tokens, "num", numMatch[0]);
        pos += numMatch[0].length;
        continue;
      }
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- Python tokenizer ---

const PYTHON_KEYWORDS = new Set([
  "def", "class", "return", "if", "elif", "else", "for", "while", "break",
  "continue", "pass", "import", "from", "as", "try", "except", "finally",
  "raise", "with", "yield", "lambda", "and", "or", "not", "in", "is",
  "global", "nonlocal", "assert", "del", "async", "await", "match", "case",
  "True", "False", "None",
]);

function tokenizePythonLine(line: string, state: TripleStringState): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;
  let expectDecl = false;

  while (pos < n) {
    if (state.quote) {
      const idx = line.indexOf(state.quote, pos);
      if (idx >= 0) {
        pushToken(tokens, "str", line.slice(pos, idx + 3));
        pos = idx + 3;
        state.quote = null;
      } else {
        pushToken(tokens, "str", line.slice(pos));
        pos = n;
      }
      continue;
    }
    const ch = line[pos]!;
    if (ch === "#") {
      pushToken(tokens, "comment", line.slice(pos));
      pos = n;
      continue;
    }
    if (ch === "@" && line.slice(0, pos).trim() === "") {
      const m = /^@[A-Za-z0-9_.]+/.exec(line.slice(pos));
      if (m) {
        pushToken(tokens, "attr", m[0]);
        pos += m[0].length;
        continue;
      }
    }
    if (line.startsWith('"""', pos) || line.startsWith("'''", pos)) {
      const q = line.slice(pos, pos + 3) as '"""' | "'''";
      const end = line.indexOf(q, pos + 3);
      if (end >= 0) {
        pushToken(tokens, "str", line.slice(pos, end + 3));
        pos = end + 3;
      } else {
        pushToken(tokens, "str", line.slice(pos));
        state.quote = q;
        pos = n;
      }
      continue;
    }
    if (ch === '"' || ch === "'") {
      const start = pos;
      pos++;
      while (pos < n) {
        if (line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === ch) { pos++; break; }
        else pos++;
      }
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }
    if (/[0-9]/.test(ch)) {
      const m = /^(?:0x[0-9a-fA-F_]+|[0-9][0-9_]*(?:\.[0-9_]+)?)/.exec(line.slice(pos));
      if (m) {
        pushToken(tokens, "num", m[0]);
        pos += m[0].length;
        continue;
      }
    }
    if (isIdentStart(ch)) {
      const start = pos;
      pos++;
      while (pos < n && isWordChar(line[pos]!)) pos++;
      const word = line.slice(start, pos);
      if (expectDecl) {
        pushToken(tokens, "decl", word);
        expectDecl = false;
      } else if (PYTHON_KEYWORDS.has(word)) {
        pushToken(tokens, "kw", word);
        expectDecl = word === "def" || word === "class";
      } else {
        pushToken(tokens, "plain", word);
      }
      continue;
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- Shell tokenizer ---

const SHELL_KEYWORDS = new Set([
  "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while",
  "until", "case", "esac", "function", "local", "export", "readonly",
  "return", "exit", "set", "trap", "shift",
]);

function tokenizeShellLine(line: string): HighlightToken[] {
  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;
  while (pos < n) {
    const ch = line[pos]!;
    if (ch === "#" && (pos === 0 || /\s/.test(line[pos - 1]!))) {
      pushToken(tokens, "comment", line.slice(pos));
      pos = n;
      continue;
    }
    if (ch === '"' || ch === "'") {
      const start = pos;
      pos++;
      while (pos < n) {
        if (ch === '"' && line[pos] === "\\" && pos + 1 < n) pos += 2;
        else if (line[pos] === ch) { pos++; break; }
        else pos++;
      }
      pushToken(tokens, "str", line.slice(start, pos));
      continue;
    }
    if (ch === "$") {
      const m = /^\$(?:\{[A-Za-z0-9_:-]+\}|[A-Za-z_][A-Za-z0-9_]*|[0-9@#?*!-])/.exec(line.slice(pos));
      if (m) {
        pushToken(tokens, "type", m[0]);
        pos += m[0].length;
        continue;
      }
    }
    if (isIdentStart(ch)) {
      const start = pos;
      pos++;
      while (pos < n && isWordChar(line[pos]!)) pos++;
      const word = line.slice(start, pos);
      pushToken(tokens, SHELL_KEYWORDS.has(word) ? "kw" : "plain", word);
      continue;
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

// --- Markdown source tokenizer (with embedded fenced code block highlighting) ---

interface MarkdownState {
  fenceMarker: string | null;
  fenceLang: CodeLanguage;
  leanState: LeanState;
  texState: TexState;
  tripleState: TripleStringState;
}

function tokenizeMarkdownLine(line: string, state: MarkdownState): HighlightToken[] {
  const fenceMatch = /^(\s*)(`{3,}|~{3,})(.*)$/.exec(line);
  if (fenceMatch) {
    const marker = fenceMatch[2]!;
    if (!state.fenceMarker) {
      state.fenceMarker = marker[0]!.repeat(marker.length);
      state.fenceLang = normalizeFenceLanguage(fenceMatch[3]);
      state.leanState = { blockDepth: 0, blockIsDoc: false, inString: false, expectDeclName: false };
      state.texState = { inDisplayMath: false };
      state.tripleState = { quote: null };
      return [{ kind: "attr", text: line }];
    }
    if (fenceMatch[3]!.trim() === "" && marker[0] === state.fenceMarker[0] && marker.length >= state.fenceMarker.length) {
      state.fenceMarker = null;
      state.fenceLang = "plain";
      return [{ kind: "attr", text: line }];
    }
  }

  if (state.fenceMarker) {
    switch (state.fenceLang) {
      case "lean": return tokenizeLeanLine(line, state.leanState);
      case "tex": return tokenizeTexLine(line, state.texState);
      case "json": return tokenizeJsonLine(line);
      case "toml": return tokenizeTomlLine(line, state.tripleState);
      case "yaml": return tokenizeYamlLine(line);
      case "python": return tokenizePythonLine(line, state.tripleState);
      case "shell": return tokenizeShellLine(line);
      default: return [{ kind: "plain", text: line }];
    }
  }

  // Heading
  if (/^\s*#{1,6}\s/.test(line)) {
    return [{ kind: "decl", text: line }];
  }
  // Blockquote
  if (/^\s*>\s?/.test(line)) {
    return [{ kind: "comment", text: line }];
  }

  const tokens: HighlightToken[] = [];
  const n = line.length;
  let pos = 0;

  // Leading list bullet
  const listMatch = /^(\s*(?:[-*+]|\d+\.)\s+)/.exec(line);
  if (listMatch) {
    pushToken(tokens, "op", listMatch[1]!);
    pos = listMatch[1]!.length;
  }

  while (pos < n) {
    const ch = line[pos]!;
    if (ch === "`") {
      const end = line.indexOf("`", pos + 1);
      if (end > pos) {
        pushToken(tokens, "type", line.slice(pos, end + 1));
        pos = end + 1;
        continue;
      }
    }
    if (ch === "$") {
      const isDisplay = line[pos + 1] === "$";
      const delim = isDisplay ? "$$" : "$";
      const end = line.indexOf(delim, pos + delim.length);
      if (end > pos) {
        pushToken(tokens, "str", line.slice(pos, end + delim.length));
        pos = end + delim.length;
        continue;
      }
    }
    if (ch === "*" && line[pos + 1] === "*") {
      const end = line.indexOf("**", pos + 2);
      if (end > pos) {
        pushToken(tokens, "kw", line.slice(pos, end + 2));
        pos = end + 2;
        continue;
      }
    }
    if (ch === "[") {
      const linkMatch = /^\[[^\]]+\]\([^)]+\)/.exec(line.slice(pos));
      if (linkMatch) {
        pushToken(tokens, "attr", linkMatch[0]);
        pos += linkMatch[0].length;
        continue;
      }
    }
    pushToken(tokens, "plain", ch);
    pos++;
  }
  return tokens;
}

export function tokenizeCodeLines(content: string, language: CodeLanguage): HighlightToken[][] {
  const rawLines = content.split("\n");
  if (language === "plain" || content.length > MAX_HIGHLIGHT_CHARS) {
    return rawLines.map((text) => (text ? [{ kind: "plain", text }] : []));
  }

  const leanState: LeanState = { blockDepth: 0, blockIsDoc: false, inString: false, expectDeclName: false };
  const texState: TexState = { inDisplayMath: false };
  const tripleState: TripleStringState = { quote: null };
  const mdState: MarkdownState = {
    fenceMarker: null,
    fenceLang: "plain",
    leanState: { blockDepth: 0, blockIsDoc: false, inString: false, expectDeclName: false },
    texState: { inDisplayMath: false },
    tripleState: { quote: null },
  };

  return rawLines.map((line) => {
    if (!line) return [];
    if (line.length > MAX_LINE_CHARS) return [{ kind: "plain", text: line }];
    switch (language) {
      case "lean": return tokenizeLeanLine(line, leanState);
      case "tex": return tokenizeTexLine(line, texState);
      case "json": return tokenizeJsonLine(line);
      case "toml": return tokenizeTomlLine(line, tripleState);
      case "yaml": return tokenizeYamlLine(line);
      case "python": return tokenizePythonLine(line, tripleState);
      case "shell": return tokenizeShellLine(line);
      case "markdown": return tokenizeMarkdownLine(line, mdState);
      default: return [{ kind: "plain", text: line }];
    }
  });
}

export function highlightCodeBlockHtml(content: string, lang?: string | null): string {
  const normalized = normalizeFenceLanguage(lang);
  const lines = tokenizeCodeLines(content, normalized);
  const body = lines
    .map((tokens) =>
      tokens
        .map((tok) =>
          tok.kind === "plain"
            ? escapeHtml(tok.text)
            : `<span class="hl-${tok.kind}">${escapeHtml(tok.text)}</span>`,
        )
        .join(""),
    )
    .join("\n");
  const langClass = normalized !== "plain" ? ` class="language-${normalized}"` : "";
  return `<pre class="hl-code-block"><code${langClass}>${body}</code></pre>`;
}
