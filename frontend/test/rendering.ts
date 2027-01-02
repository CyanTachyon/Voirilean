import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { join, resolve } from "node:path";
import { detectCodeLanguage, highlightCodeBlockHtml, tokenizeCodeLines } from "../client/highlight";
import { renderInlineMathHtml, renderMarkdownMath, renderTex, resolveDocumentLink } from "../client/math";
import { buildModuleImportEdges, layerColor } from "../client/lean/LeanShared";
import { buildLeanBloomLayout, computeDirectionalCone, resolveLeanNodeRgb } from "../client/lean/leanLayout";
import { buildLeanHierarchy, computeLeanAtlasLayout, projectLeanAtlasCut } from "../client/lean/leanAtlasLayout";
import { computeBundledCurve, placeLabelsCollisionFree, SpatialHashGrid } from "../client/lean/leanGraphGeometry";
import { appendCappedText, computeProgressPercent, formatProgressPercent, formatTokens, liveDuration, middleTruncatePath } from "../client/format";
import { CARD_KIND_LABELS, compareProjects, feedbackKindTone, feedbackReasonTone, jobStateLabel, jobStateTone, patchJobProgressRow, sessionStateTone, sessionStatusLabel, sessionStatusTone } from "../client/domain";
import { detectRenderableDocKind } from "../client/RenderedMathView";
import { parseAccountTab, parseInitialLocation, viewURL } from "../client/navigation";
import { COSMOS_SVG_INTERACT_TAIL_MS, CosmosLabelLayer, shouldSyncCosmosLabels, type BodyLabelSpec, type GalaxyLabelSpec, type SvgElementLike } from "../client/cosmos/cosmosLabelLayer";
import { bodyVisualExtent, buildCardDagLayout, buildGalaxyBodies, buildUniverseGalaxies, buildGalaxyOrientationBasis, evaluateUniverseGalaxyCenter, transformLocalToGalaxyWorld, evaluateSpacetimeWellY, evaluateSpacetimeSlopeAngle, UNIVERSE_REF_BASIN_SCALE, UNIVERSE_ORIGIN_POS, UNIVERSE_ORBIT_SPEED, CARD_DAG_NODE_H, CARD_DAG_NODE_W, effectiveOrbitRadius, evaluateWorldPositions, statusPointRgb, SYNTHETIC_TERMINAL_ID } from "../client/cosmos/cosmosLayout";
import { SHADER_SOURCES } from "../client/cosmos/cosmosShaders";
import { agentRunElapsedSec, durationInputToMinutes, formatModelOptionLabel, mergeEventsBySeq } from "../client/mission/AgentRunDrawer";
import { formatCompactElapsed, formatModelShort, inferModelFamily, resolveDispatchCardStatus, resolveExecutionBandTone } from "../client/mission/DispatchCardIcons";
import { diffLeaderboardMetrics } from "../client/Leaderboard";
import type { AgentRunEventDto, ProgressNode, ProjectSummary } from "../client/schema";

function assert(cond: unknown, msg: string): asserts cond {
  if (!cond) throw new Error(`ASSERTION FAILED: ${msg}`);
}

// 1. Language & renderable kind detection
assert(detectCodeLanguage("src/Impl/Main.lean") === "lean", "lean ext");
assert(detectCodeLanguage("notes/C01.tex") === "tex", "tex ext");
assert(detectCodeLanguage("OVERVIEW.md") === "markdown", "md ext");
assert(detectCodeLanguage("lakefile.toml", "markdown") === "toml", "toml ext must beat markdown fallback");
assert(detectCodeLanguage("lake-manifest.json", "json") === "json", "json ext");
assert(detectCodeLanguage("lean-toolchain", "markdown") === "plain", "lean-toolchain must stay plain");
assert(detectCodeLanguage("docs/refs.bib", "markdown") === "tex", "bib ext");
assert(detectCodeLanguage("scripts/voirilean.py") === "python", "py ext");

assert(detectRenderableDocKind("notes/P01.tex", "tex") === "tex", "tex renderable");
assert(detectRenderableDocKind("docs/guide.md", "markdown") === "markdown", "md renderable");
assert(detectRenderableDocKind("lakefile.toml", "markdown") === null, "toml must NOT be rendered as markdown");
assert(detectRenderableDocKind("lean-toolchain", "markdown") === null, "lean-toolchain must NOT be rendered as markdown");
assert(detectRenderableDocKind("src/Targets/C01.lean", "lean") === null, "lean must NOT be rendered as markdown");

// 2. Lean 4 cross-line nested block comment, docstring, decl, tactic, danger highlight
const leanSample = [
  "/-! Module doc",
  "  /- nested comment -/",
  "  still doc -/",
  "@[simp] theorem my_add_zero (n : ℕ) : n + 0 = n := by",
  "  -- line comment",
  "  have h := s!\"val={n}\"",
  "  sorry",
].join("\n");

const leanLines = tokenizeCodeLines(leanSample, "lean");
assert(leanLines.length === 7, `expected 7 lines, got ${leanLines.length}`);
assert(leanLines[0]!.every((t) => t.kind === "doc"), "line 1 must be doc");
assert(leanLines[1]!.every((t) => t.kind === "doc"), "line 2 nested comment must remain doc");
assert(leanLines[2]!.every((t) => t.kind === "doc"), "line 3 closing must remain doc");
assert(leanLines[3]!.some((t) => t.kind === "attr" && t.text === "@[simp]"), "attr @[simp]");
assert(leanLines[3]!.some((t) => t.kind === "kw" && t.text === "theorem"), "kw theorem");
assert(leanLines[3]!.some((t) => t.kind === "decl" && t.text === "my_add_zero"), "decl my_add_zero");
assert(leanLines[3]!.some((t) => t.kind === "type" && t.text === "ℕ"), "unicode type ℕ");
assert(leanLines[4]!.some((t) => t.kind === "comment" && t.text.includes("-- line comment")), "line comment");
assert(leanLines[5]!.some((t) => t.kind === "str" && t.text.includes('s!"val={n}"')), "interpolated string");
assert(leanLines[6]!.some((t) => t.kind === "danger" && t.text === "sorry"), "sorry must be danger");
const leanExtra = tokenizeCodeLines('axiom «bad_ax» : False\nunsafe def rawStr := r#"hi"#', "lean");
assert(leanExtra[0]!.some((t) => t.kind === "danger" && t.text === "axiom") && leanExtra[0]!.some((t) => t.kind === "decl" && t.text === "«bad_ax»"), "axiom danger + guillemet decl");
assert(leanExtra[1]!.some((t) => t.kind === "danger" && t.text === "unsafe") && leanExtra[1]!.some((t) => t.kind === "str" && t.text === 'r#"hi"#'), "unsafe danger + raw string");

// 3. Oversized line safety guard
const hugeLine = "theorem " + "x".repeat(5000);
const hugeTokens = tokenizeCodeLines(hugeLine, "lean");
assert(hugeTokens.length === 1 && hugeTokens[0]![0]!.kind === "plain", "oversized line must fallback to plain");

// 4. TeX rendering enhancements (starred theorem, \chapter, \verb, lstlisting, KaTeX math)
const texSample = String.raw`
\chapter{Main Sieve}
\begin{lemma*}[Key Bound]
For $x > 1$, use \verb|Nat.add_zero| and
\begin{eqnarray*}
  a & = & b + c
\end{eqnarray*}
\end{lemma*}
\begin{lstlisting}[language=lean]
theorem foo : True := trivial
\end{lstlisting}
`;
const texRes = renderTex(texSample);
assert(texRes.html.includes('<h1 class="tex-heading">Main Sieve</h1>'), "chapter h1");
assert(texRes.html.includes("Lemma · Key Bound"), "starred lemma environment");
assert(texRes.html.includes("<code>Nat.add_zero</code>"), "\\verb rendering");
assert(texRes.html.includes("katex"), "KaTeX output present");
assert(texRes.mathCount >= 2, `expected >= 2 math blocks, got ${texRes.mathCount}`);
assert(texRes.html.includes('<span class="hl-kw">theorem</span>'), "lstlisting lean highlight");
assert(texRes.html.includes('<span class="hl-decl">foo</span>'), "lstlisting decl highlight");
assert(parseInitialLocation("?projectId=implicit-atlas&cardMode=dag").projectId === "implicit-atlas" && parseInitialLocation("?projectId=implicit-atlas&cardMode=dag").cardMode === "dag", "parseInitialLocation must support projectId & cardMode=dag deep-link");
const cechRes = renderTex(String.raw`\v{C}ech cohomology`);
assert(cechRes.html.includes("Čech cohomology") && cechRes.warnings.length === 0, "caron accent \\v{C}ech must render cleanly with zero warnings");
const mathAriaRes = renderTex("For $R$");
assert(mathAriaRes.html.includes('role="math"') && mathAriaRes.html.includes('aria-label="R"'), "KaTeX math wrappers must expose role=math and aria-label for accessibility");
const metaTexRes = renderTex(String.raw`\title{Demo Note}\author{Alice}\date{2026}\maketitle` + "\n" + String.raw`Use \code{foo\_bar} and \lean{Nat.zero}`);
assert(
  metaTexRes.html.includes("<h1>Demo Note</h1>") &&
    metaTexRes.html.includes("<code>foo_bar</code>") &&
    metaTexRes.html.includes("<code>Nat.zero</code>") &&
    !metaTexRes.html.includes("tex-unsupported"),
  "standalone TeX \\title/\\author/\\date and \\code/\\lean must render cleanly with zero tex-unsupported",
);
const pandocMd = [
  "- Smooth manifold (C\\^`\\infty`{=tex}) with bundle (E`\\to `{=tex}B)",
  "- Zero locus (S=s\\^{-1}(0)) and homology (H_d(B;`\\mathbb `{=tex}Q))",
  "\\[ `\\varprojlim`{=tex}_{S `\\subseteq`{=tex} W} H_d(W; `\\mathbb`{=tex} Q) \\]",
  "\\[ `\\text{Implicit Atlas}`{=tex} `\\longrightarrow`{=tex} `\\text{VFC}`{=tex} \\]",
].join("\n");
const pandocRes = renderMarkdownMath(pandocMd);
assert(
  pandocRes.mathCount >= 5 && !pandocRes.html.includes("{=tex}") && pandocRes.warnings.length === 0 && pandocRes.html.includes("katex"),
  "Pandoc {=tex} / \\^ math and \\varprojlim macro in Markdown must render via KaTeX with zero warnings",
);
const pandocEscapedMd = [
  "-   VFC 不是直接取 (H_d(B;`\\mathbb `{=tex}Q)) 中的类： \\[",
  "    `\\operatorname{LocalClass}`{=tex}*d(S) =",
  "    `\\varprojlim`{=tex}*{S`\\subseteq `{=tex}W`\\subseteq `{=tex}B}",
  "    H_d(W;`\\mathbb `{=tex}Q). \\]",
  "",
  "\\[ \\[X\\]\\^{`\\mathrm{vir}`{=tex}} `\\in`{=tex} `\\overline `{=tex}H_d(X;`\\mathfrak `{=tex}o_X\\^`\\vee`{=tex}). \\]",
].join("\n");
const pandocEscRes = renderMarkdownMath(pandocEscapedMd);
assert(
  pandocEscRes.mathCount === 3 &&
    pandocEscRes.warnings.length === 0 &&
    !pandocEscRes.html.includes("\\(") &&
    !pandocEscRes.html.includes("\\[") &&
    !pandocEscRes.html.includes("{=tex}") &&
    pandocEscRes.html.includes("katex"),
  "Pandoc mid-line \\[...\\], nested-paren (H_d(B;...)), and inner \\[X\\] brackets must render via KaTeX with zero warnings",
);
const importEdgeRes = buildModuleImportEdges([
  { id: "src.Pkg.Specs.Base", path: "src/Pkg/Specs/Base.lean", imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 1, declarationIndex: [] },
  { id: "src.Pkg.Impl.Main", path: "src/Pkg/Impl/Main.lean", imports: ["Pkg.Specs.Base", "Mathlib.Data.Nat.Basic"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] },
]);
assert(
  importEdgeRes.length === 1 && importEdgeRes[0]!.from === "src.Pkg.Specs.Base" && importEdgeRes[0]!.to === "src.Pkg.Impl.Main",
  "buildModuleImportEdges must resolve Lean imports without src. prefix against src.-prefixed module IDs",
);

// 5. Markdown math + highlighted fenced code block + strict HTML escaping
const mdSample = [
  "# Overview",
  "",
  "Inline math $\\sum_{k=1}^n k = \\frac{n(n+1)}{2}$.",
  "",
  "```lean",
  "theorem demo (x : ℝ) : x = x := by rfl -- <script>alert(1)</script>",
  "```",
].join("\n");
const mdRes = renderMarkdownMath(mdSample);
assert(mdRes.mathCount === 1, `expected 1 markdown math, got ${mdRes.mathCount}`);
assert(mdRes.html.includes("katex"), "markdown KaTeX rendered");
assert(mdRes.html.includes('<pre class="hl-code-block"><code class="language-lean">'), "markdown code fence highlighted");
assert(mdRes.html.includes('<span class="hl-tactic">rfl</span>'), "markdown lean tactic highlighted");
assert(!mdRes.html.includes("<script>"), "raw script tag must be escaped");
assert(mdRes.html.includes("&lt;script&gt;"), "escaped script tag present");

// 6. Highlight HTML helper + expanded resolveDocumentLink + PrismJS smoke tests
const jsonHtml = highlightCodeBlockHtml('{"a": 1, "b": true}', "json");
assert(jsonHtml.includes('<span class="hl-type">&quot;a&quot;</span>'), "json key highlighted");
assert(jsonHtml.includes('<span class="hl-num">1</span>'), "json number highlighted");
assert(jsonHtml.includes('<span class="hl-kw">true</span>'), "json bool highlighted");
assert(resolveDocumentLink("../lakefile.toml", "docs/readme.md")?.path === "lakefile.toml", "toml relative link resolved");

// 6b. PrismJS tokenization smoke assertions (toml, yaml, python, shell, tex, markdown) & oversized line fallback
const tomlLines = tokenizeCodeLines('[package]\nname = "voirilean"\ncount = 42\nenabled = true # note', "toml");
assert(tomlLines.length === 4, `toml line count mismatch: ${tomlLines.length}`);
assert(tomlLines[0]!.some((t) => t.kind === "type" && t.text === "package"), "toml table highlighted");
assert(tomlLines[1]!.some((t) => t.kind === "type" && t.text === "name") && tomlLines[1]!.some((t) => t.kind === "str" && t.text === '"voirilean"'), "toml key & string");
assert(tomlLines[2]!.some((t) => t.kind === "num" && t.text === "42"), "toml number");
assert(tomlLines[3]!.some((t) => t.kind === "kw" && t.text === "true") && tomlLines[3]!.some((t) => t.kind === "comment"), "toml bool & comment");

const yamlLines = tokenizeCodeLines("name: voirilean\ncount: 7\nenabled: false\n# comment", "yaml");
assert(yamlLines.length === 4, `yaml line count mismatch: ${yamlLines.length}`);
assert(yamlLines[0]!.some((t) => t.kind === "type" && t.text === "name"), "yaml key highlighted");
assert(yamlLines[1]!.some((t) => t.kind === "num" && t.text === "7"), "yaml number");
assert(yamlLines[2]!.some((t) => t.kind === "kw" && t.text === "false"), "yaml bool");
assert(yamlLines[3]!.some((t) => t.kind === "comment"), "yaml comment");

const pyLines = tokenizeCodeLines('@cache\ndef solve(x: int) -> str:\n    return "ok" # hi', "python");
assert(pyLines.length === 3, `python line count mismatch: ${pyLines.length}`);
assert(pyLines[0]!.some((t) => t.kind === "attr" && t.text.includes("@cache")), "python decorator");
assert(pyLines[1]!.some((t) => t.kind === "kw" && t.text === "def") && pyLines[1]!.some((t) => t.kind === "decl" && t.text === "solve"), "python def & fn");
assert(pyLines[2]!.some((t) => t.kind === "str" && t.text === '"ok"') && pyLines[2]!.some((t) => t.kind === "comment"), "python str & comment");

const shLines = tokenizeCodeLines('# run\nexport FOO="bar"\nif [ -f "$FOO" ]; then echo 42; fi', "shell");
assert(shLines.length === 3, `shell line count mismatch: ${shLines.length}`);
assert(shLines[0]!.some((t) => t.kind === "comment"), "shell comment");
assert(shLines[1]!.some((t) => t.kind === "str" && t.text === '"bar"'), "shell string");
assert(shLines[2]!.some((t) => t.kind === "kw" && t.text === "if") && shLines[2]!.some((t) => t.kind === "attr" && t.text === "$FOO"), "shell kw & variable");

const texTokLines = tokenizeCodeLines("\\section{Intro}\n$x + 1 = 2$ % note", "tex");
assert(texTokLines.length === 2, `tex line count mismatch: ${texTokLines.length}`);
assert(texTokLines[0]!.some((t) => t.kind === "decl" && t.text === "\\section"), "tex command");
assert(texTokLines[1]!.some((t) => t.kind === "str") && texTokLines[1]!.some((t) => t.kind === "comment"), "tex math & comment");

const mdTokLines = tokenizeCodeLines("# Heading\n\n**bold** and [doc](https://example.com)", "markdown");
assert(mdTokLines.length === 3 && mdTokLines[1]!.length === 0, "markdown preserves empty lines");
assert(mdTokLines[0]!.some((t) => t.kind === "kw" && t.text.includes("Heading")), "markdown heading");
assert(mdTokLines[2]!.some((t) => t.kind === "kw" && t.text === "bold") && mdTokLines[2]!.some((t) => t.kind === "str" && t.text.includes("https://example.com")), "markdown bold & url");

const hugeJsonLine = `{"a": "${"x".repeat(4500)}"}\n{"b": 2}`;
const hugeJsonLines = tokenizeCodeLines(hugeJsonLine, "json");
assert(
  hugeJsonLines.length === 2 &&
    hugeJsonLines[0]!.length === 1 && hugeJsonLines[0]![0]!.kind === "plain" &&
    hugeJsonLines[1]!.some((t) => t.kind === "num" && t.text === "2"),
  "oversized Prism line must fallback to plain while keeping normal lines highlighted",
);

// 7. 3D Cosmos Layout & Multi-Scale Depth-17 Chain Safety
function makeNode(overrides: Partial<ProgressNode> & { id: string }): ProgressNode {
  return { title: overrides.id, cardKind: "PROOF", status: "ready", priority: 10, splitDepth: 0, parentCardCode: null, splitRolledBack: false, ...overrides };
}

// 7a. 1-card GENESIS-only project -> nascent singularity + GENESIS white hole, zero NaN
const genesisOnly = buildGalaxyBodies([makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "ready" })], []);
assert(genesisOnly.some((b) => b.visualKind === "blackhole" && b.node === null), "synthetic nascent singularity expected");
assert(genesisOnly.some((b) => b.id === "GENESIS" && b.visualKind === "whitehole"), "GENESIS white hole expected");
const genesisWorld = evaluateWorldPositions(genesisOnly, 12.5);
for (const [id, pos] of genesisWorld.entries()) {
  assert(pos.every((v) => Number.isFinite(v)), `non-finite position for ${id}`);
}

// 7b. Multi-star project with planets, moons, SPEC crystal, and debris separation
const multiNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "completed" }),
  makeNode({ id: "D01", cardKind: "SPEC", status: "completed", parentCardCode: "GENESIS" }),
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" }),
  makeNode({ id: "P01", status: "active", parentCardCode: "TERMINAL" }),
  makeNode({ id: "P02", status: "completed", parentCardCode: "TERMINAL" }),
  makeNode({ id: "P01A", status: "ready", parentCardCode: "P01", splitDepth: 2 }),
  makeNode({ id: "P01B", status: "canceled", parentCardCode: "P01", splitDepth: 2, splitRolledBack: true }),
];
const multiBodies = buildGalaxyBodies(multiNodes, [
  { source: "P01A", target: "P01" },
  { source: "P01B", target: "P01" },
  { source: "P01", target: "TERMINAL" },
  { source: "P02", target: "TERMINAL" },
]);
const bodyById = new Map(multiBodies.map((b) => [b.id, b]));
assert(bodyById.get("TERMINAL")?.visualKind === "blackhole", "TERMINAL must be blackhole");
const d01Body = bodyById.get("D01");
const genesisBody = bodyById.get("GENESIS");
assert(d01Body?.visualKind === "crystal", "GENESIS SPEC child must be crystal");
assert(
  d01Body !== undefined && genesisBody !== undefined && d01Body.baseR >= 0.6 && d01Body.hasRing === true && d01Body.orbitR > 2.42 * genesisBody.baseR,
  `GENESIS SPEC planet D01 must have planetary baseR>=0.6, hasRing=true & safe orbit clearance, got baseR=${d01Body?.baseR} orbitR=${d01Body?.orbitR}`,
);
assert(bodyById.get("P01")?.visualKind === "star", "top-level PROOF child must be star");
assert(bodyById.get("P01A")?.visualKind === "planet", "live child must be planet");
assert(bodyById.get("P01B") === undefined, "canceled child must be excluded from 3D cosmos bodies");

// 7b2. Tier-2 SPEC planet + Tier-3 moon ring clearance & status-aware SPEC point palette
const specTierNodes: ProgressNode[] = [
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" }),
  makeNode({ id: "S01", cardKind: "PROOF", status: "completed", parentCardCode: "TERMINAL" }),
  makeNode({ id: "SP02", cardKind: "SPEC", status: "active", parentCardCode: "S01", splitDepth: 2 }),
  makeNode({ id: "SP02_M", cardKind: "PROOF", status: "ready", parentCardCode: "SP02", splitDepth: 3 }),
];
const specTierById = new Map(buildGalaxyBodies(specTierNodes, []).map((b) => [b.id, b]));
const sp02Body = specTierById.get("SP02");
const sp02Moon = specTierById.get("SP02_M");
assert(
  sp02Body !== undefined && sp02Moon !== undefined && sp02Body.hasRing === true && sp02Moon.orbitR >= 2.85 * sp02Body.baseR,
  `Tier-3 moon must clear Tier-2 SPEC planet rings (>= 2.85*baseR), got moon.orbitR=${sp02Moon?.orbitR} vs 2.85*baseR=${(sp02Body?.baseR ?? 0) * 2.85}`,
);
const specCompletedRgb = statusPointRgb("completed", 0, "crystal");
const specActiveRgb = statusPointRgb("active", 0, "crystal");
const specBlockedRgb = statusPointRgb("blocked", 0, "crystal");
const specErrorRgb = statusPointRgb("error", 0, "crystal");
assert(
  specCompletedRgb[0] > specCompletedRgb[2] &&
    specActiveRgb[2] > specActiveRgb[0] &&
    specErrorRgb[0] > 0.9 && specErrorRgb[2] < 0.35 &&
    Math.abs(specBlockedRgb[0] - specCompletedRgb[0]) > 0.2,
  "statusPointRgb for SPEC crystal planets must distinguish completed/active/blocked/error states",
);

// 7c. Depth-17 deep-split chain -> finite positive radii >= 0.0015 & non-overlapping clearances
const deepChain: ProgressNode[] = [makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" })];
const deepEdges: { source: string; target: string }[] = [];
for (let depth = 1; depth <= 17; depth++) {
  const id = `L${depth}`;
  const parentId = depth === 1 ? "TERMINAL" : `L${depth - 1}`;
  deepChain.push(makeNode({ id, status: depth === 17 ? "ready" : "blocked", parentCardCode: parentId, splitDepth: depth }));
  deepEdges.push({ source: id, target: parentId });
}
const deepBodies = buildGalaxyBodies(deepChain, deepEdges);
const deepById = new Map(deepBodies.map((b) => [b.id, b]));
assert(deepBodies.length >= 18, `expected >= 18 bodies in depth-17 chain, got ${deepBodies.length}`);
assert(
  deepBodies.filter((b) => b.visualKind === "star").length >= 14,
  `expected >= 14 promoted sector stars in depth-17 chain, got ${deepBodies.filter((b) => b.visualKind === "star").length}`,
);
assert((deepById.get("L3")?.orbitR ?? 0) > 2.0, `promoted star L3 must spread visibly (>2.0), got ${deepById.get("L3")?.orbitR}`);
assert((deepById.get("L17")?.orbitR ?? 0) > 2.0, `tier-3 moon L17 must spread visibly (>2.0), got ${deepById.get("L17")?.orbitR}`);
for (const b of deepBodies) {
  assert(b.tier >= 0 && b.tier <= 3, `body ${b.id} exceeded max 3 orbital tiers: tier=${b.tier}`);
  assert(Number.isFinite(b.baseR) && b.baseR >= 0.02, `body ${b.id} baseR out of bounds: ${b.baseR}`);
  assert(Number.isFinite(b.orbitR) && b.orbitR >= 0, `body ${b.id} orbitR invalid: ${b.orbitR}`);
  if (b.parentId && !b.fixedPos) {
    const parent = deepById.get(b.parentId);
    assert(parent !== undefined, `missing parent ${b.parentId} for ${b.id}`);
    assert(
      b.orbitR > 2.42 * parent.baseR,
      `orbit clearance violated for ${b.id}: orbitR=${b.orbitR}, parent.baseR=${parent.baseR}`,
    );
  }
}
const deepWorld = evaluateWorldPositions(deepBodies, 42.0);
assert(deepWorld.size === deepBodies.length, "evaluateWorldPositions must compute every body");
for (const [id, pos] of deepWorld.entries()) {
  assert(pos.every((v) => Number.isFinite(v)), `non-finite deep position for ${id}`);
}

// 7d. Multi-project universe galaxy spacing (zero overlap)
const sampleProjects: ProjectSummary[] = ["selberg", "riemann", "hodge", "langlands"].map((id, idx) => ({
  id,
  moduleRoot: id.toUpperCase(),
  title: id.toUpperCase(),
  goal: "Formalize " + id,
  status: "ACTIVE",
  leanToolchain: "leanprover/lean4:v4.16.0",
  headRevisionSeq: idx + 1,
  config: {
    maxChildrenPerSplit: 6,
    maxSplitDepth: 6,
    invalidStatementThreshold: 3,
    tooHardThreshold: 5,
    deduplicateInvalidBySameUser: true,
    requireTerminalApproval: true,
    autoRollbackGenesis: false,
    requireCardNotes: false,
  },
  completedCards: idx * 5,
  totalCards: 20 + idx * 10,
  activeSessions: idx,
  readyWorkers: 4,
  codeStats: {
    leanFiles: 10,
    leanTotalLines: 1000,
    leanCodeLines: 800,
    declarations: 50,
    theorems: 30,
    definitions: 20,
    noteFiles: 3,
    noteLines: 200,
    docFiles: 1,
    docBytes: 1024,
  },
}));
const galaxies = buildUniverseGalaxies(sampleProjects);
const galaxiesAgain = buildUniverseGalaxies([...sampleProjects].reverse());
assert(galaxies.length === 4, "expected 4 galaxies");
for (let i = 0; i < galaxies.length; i++) {
  assert(galaxies[i]!.project.id === galaxiesAgain[i]!.project.id, `galaxy ordering must be deterministic at ${i}`);
  assert(
    Math.abs(galaxies[i]!.center[0] - galaxiesAgain[i]!.center[0]) < 1e-6 &&
      Math.abs(galaxies[i]!.center[1] - galaxiesAgain[i]!.center[1]) < 1e-6 &&
      Math.abs(galaxies[i]!.center[2] - galaxiesAgain[i]!.center[2]) < 1e-6,
    `galaxy coordinates must be immutable for ${galaxies[i]!.project.id}`,
  );
  for (let j = i + 1; j < galaxies.length; j++) {
    const dx = galaxies[i]!.center[0] - galaxies[j]!.center[0];
    const dy = galaxies[i]!.center[1] - galaxies[j]!.center[1];
    const dz = galaxies[i]!.center[2] - galaxies[j]!.center[2];
    const dist = Math.hypot(dx, dy, dz);
    assert(
      dist > galaxies[i]!.radius + galaxies[j]!.radius + 1500,
      `galaxies ${i} & ${j} too close: dist=${dist}, rSum=${galaxies[i]!.radius + galaxies[j]!.radius}`,
    );
  }
}
// The primordial well is independent of the galaxy centroid, including for one project.
const solo = buildUniverseGalaxies([sampleProjects[0]!])[0]!;
assert(solo.orbitR >= 3200 && Math.hypot(...UNIVERSE_ORIGIN_POS) === 0, "single project must orbit the origin");
const quarter = evaluateUniverseGalaxyCenter(solo, Math.PI / (2 * UNIVERSE_ORBIT_SPEED));
assert(Math.hypot(quarter[0] + solo.center[2], quarter[2] - solo.center[0]) < 1e-8, "quarter orbit must rotate XZ");
const crowded = buildUniverseGalaxies(Array.from({ length: 50 }, (_, i) => ({ ...sampleProjects[0]!, id: "large-" + i, totalCards: 4000 })));
for (const g of [solo, ...galaxies, ...crowded]) {
  const height = (r: number) => evaluateSpacetimeWellY(r, UNIVERSE_REF_BASIN_SCALE);
  assert(Math.abs(g.orbitY - height(g.orbitR)) < 1e-6, "galaxy center must sit on the same basin at every scale");
  const slope = Math.atan((height(g.orbitR + 0.01) - height(g.orbitR - 0.01)) / 0.02);
  assert(Math.abs(slope - evaluateSpacetimeSlopeAngle(g.orbitR, UNIVERSE_REF_BASIN_SCALE)) < 1e-8, "radial derivative");
  assert(g.tilt >= 0 && g.tilt <= Math.PI * 6.5 / 180 && Math.abs(g.tilt - Math.min(Math.PI / 30, slope * 0.38)) < 1e-8, "damped inclination");
}
for (const [i, g] of crowded.entries()) {
  assert(g.orbitR >= Math.max(3200, g.radius + 1600), "orbital bounds");
  for (const time of [0, 1324, 1e9]) {
    const p = evaluateUniverseGalaxyCenter(g, time);
    assert(Math.abs(Math.hypot(p[0], p[2]) - g.orbitR) < 1e-8 && p[1] === g.orbitY, "orbit must preserve radius and height");
    const normal = buildGalaxyOrientationBasis(g, 1, time)[1];
    assert(Math.abs((normal[0] * p[0] + normal[2] * p[2]) / g.orbitR + Math.sin(g.tilt)) < 1e-8, "orbiting normal must face inward");
    for (let j = 0; j < i; ++j) {
      const other = crowded[j]!;
      const q = evaluateUniverseGalaxyCenter(other, time);
      assert(Math.hypot(p[0] - q[0], p[1] - q[1], p[2] - q[2]) > g.radius + other.radius + 1500, "orbit clearance");
    }
  }
}
for (const weight of [0, 1e-8, 0.5, 1]) {
  const basis = buildGalaxyOrientationBasis(solo, weight);
  const p = transformLocalToGalaxyWorld([3, 4, 12], quarter, basis);
  const delta = p.map((x, i) => x - quarter[i]!);
  assert(Math.abs(Math.hypot(...delta) - 13) < 1e-8, "tilt must preserve local distances");
  assert(Math.abs(basis[1][1] - Math.cos(weight * solo.tilt)) < 1e-8, "tilt must level smoothly");
  if (weight < 1e-6) assert(delta[0] === 3 && delta[1] === 4 && delta[2] === 12, "level basis must be identity");
}

// 7d2. Unified project ordering: ACTIVE -> COMPLETED -> ARCHIVED, then createdAt ASC, tie-break by id
const mixedProjects: ProjectSummary[] = [
  { ...sampleProjects[0]!, id: "aaa-archived", status: "ARCHIVED", createdAt: "2025-01-01T00:00:00Z" },
  { ...sampleProjects[1]!, id: "bbb-completed-late", status: "COMPLETED", createdAt: "2026-04-01T00:00:00Z" },
  { ...sampleProjects[2]!, id: "ccc-active-late", status: "ACTIVE", createdAt: "2026-05-01T00:00:00Z" },
  { ...sampleProjects[3]!, id: "zzz-active-early", status: "ACTIVE", createdAt: "2026-02-01T00:00:00Z" },
  { ...sampleProjects[0]!, id: "mmm-completed-early", status: "COMPLETED", createdAt: "2026-01-10T00:00:00Z" },
  { ...sampleProjects[1]!, id: "bbb-active-tie", status: "ACTIVE", createdAt: "2026-02-01T00:00:00Z" },
];
const expectedProjectOrder = ["bbb-active-tie", "zzz-active-early", "ccc-active-late", "mmm-completed-early", "bbb-completed-late", "aaa-archived"];
const sortedMixed = [...mixedProjects].sort(compareProjects).map((p) => p.id);
assert(
  JSON.stringify(sortedMixed) === JSON.stringify(expectedProjectOrder),
  `compareProjects order mismatch: expected=${JSON.stringify(expectedProjectOrder)} got=${JSON.stringify(sortedMixed)}`,
);
const mixedGalaxies = buildUniverseGalaxies(mixedProjects).map((g) => g.project.id);
const mixedGalaxiesRev = buildUniverseGalaxies([...mixedProjects].reverse()).map((g) => g.project.id);
assert(
  JSON.stringify(mixedGalaxies) === JSON.stringify(expectedProjectOrder) &&
    JSON.stringify(mixedGalaxiesRev) === JSON.stringify(expectedProjectOrder),
  `buildUniverseGalaxies must follow ACTIVE->COMPLETED->ARCHIVED + createdAt ASC deterministically: got=${JSON.stringify(mixedGalaxies)}`,
);

// 7e. 2D Card DAG layout (small + 300-node large-graph aspect ratio check)
const dag = buildCardDagLayout(
  multiNodes,
  [{ source: "P01A", target: "P01" }, { source: "P01", target: "TERMINAL" }, { source: "P02", target: "TERMINAL" }],
  false,
);
assert(dag.nodes.length === 6, `expected 6 live nodes in DAG (debris hidden), got ${dag.nodes.length}`);
assert(dag.edges.length === 3, `expected 3 edges in DAG, got ${dag.edges.length}`);
const dagAll = buildCardDagLayout(
  multiNodes,
  [{ source: "P01A", target: "P01" }, { source: "P01B", target: "P01" }, { source: "P01", target: "TERMINAL" }, { source: "P02", target: "TERMINAL" }],
  true,
);
assert(
  dagAll.nodes.length === 7 && dagAll.byId.has("P01B"),
  `expected all 7 nodes including canceled P01B when showDebris=true, got ${dagAll.nodes.length}`,
);
for (const n of dag.nodes) {
  assert(Number.isFinite(n.x) && Number.isFinite(n.y), `non-finite DAG coordinate for ${n.node.id}`);
}
const largeNodes: ProgressNode[] = [makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" })];
const largeEdges: { source: string; target: string }[] = [];
for (let i = 0; i < 299; i++) {
  const id = `N${String(i).padStart(3, "0")}`;
  largeNodes.push(makeNode({ id, parentCardCode: "TERMINAL", status: "completed" }));
  largeEdges.push({ source: id, target: "TERMINAL" });
}
const largeDag = buildCardDagLayout(largeNodes, largeEdges, false);
const minDagY = Math.min(...largeDag.nodes.map((n) => n.y));
assert(largeDag.height < 4000, `300-node DAG height must stay compact (<4000), got ${largeDag.height}`);
assert(minDagY < 400, `300-node DAG top-most node must sit near top (<400), got ${minDagY}`);

// 7e2. Sugiyama min-span layering, waypoint routing, isolated strip & zero-overlap check
// Mirrors implicit-atlas: VA02T -> VA02V -> VA02 alongside VA02T -> VA02R -> VA02B -> VA02 + a deep 15-node spine feeding TERMINAL + isolated GENESIS
const sugNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "completed" }),
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" }),
  makeNode({ id: "VA02T", status: "completed" }),
  makeNode({ id: "VA02V", status: "completed" }),
  makeNode({ id: "VA02R", status: "completed" }),
  makeNode({ id: "VA02B", status: "completed" }),
  makeNode({ id: "VA02", status: "active" }),
];
const sugEdges: { source: string; target: string }[] = [
  { source: "VA02T", target: "VA02V" },
  { source: "VA02V", target: "VA02" },
  { source: "VA02T", target: "VA02R" },
  { source: "VA02R", target: "VA02B" },
  { source: "VA02B", target: "VA02" },
  { source: "VA02", target: "TERMINAL" },
];
for (let i = 0; i < 15; i++) {
  const id = `S${String(i).padStart(2, "0")}`;
  sugNodes.push(makeNode({ id, status: "completed" }));
  if (i > 0) sugEdges.push({ source: `S${String(i - 1).padStart(2, "0")}`, target: id });
}
sugEdges.push({ source: "S14", target: "TERMINAL" });
const sugDag = buildCardDagLayout(sugNodes, sugEdges, true);
assert(sugDag.nodes.length === sugNodes.length, `Sugiyama DAG lost nodes: ${sugDag.nodes.length}/${sugNodes.length}`);
const va02T = sugDag.byId.get("VA02T")!;
const va02V = sugDag.byId.get("VA02V")!;
const va02 = sugDag.byId.get("VA02")!;
const genIso = sugDag.byId.get("GENESIS")!;
assert(
  va02.col - va02V.col >= 1 && va02.col - va02V.col <= 2,
  `min-span layering must keep VA02V tightly next to VA02 (<=2 cols), got VA02V.col=${va02V.col}, VA02.col=${va02.col}`,
);
assert(
  va02.col - va02T.col <= 3,
  `min-span layering must keep VA02T->VA02V->VA02 compact (<=3 cols), got VA02T.col=${va02T.col}, VA02.col=${va02.col}`,
);
// Every connected edge flows strictly left-to-right
for (const e of sugDag.edges) {
  const s = sugDag.byId.get(e.source)!;
  const t = sugDag.byId.get(e.target)!;
  assert(t.x > s.x, `edge ${e.source}->${e.target} must flow left-to-right: ${s.x} -> ${t.x}`);
}
// Span > 1 edge (VA02V -> VA02 if col diff === 2) must carry waypoints
const va02VEdge = sugDag.edges.find((e) => e.source === "VA02V" && e.target === "VA02")!;
if (va02.col - va02V.col > 1) {
  assert(
    Array.isArray(va02VEdge.waypoints) && va02VEdge.waypoints.length === va02.col - va02V.col - 1,
    `span>1 edge VA02V->VA02 must carry ${va02.col - va02V.col - 1} waypoints`,
  );
}
// Isolated GENESIS must have finite coordinates and zero overlap with any other node
assert(Number.isFinite(genIso.x) && Number.isFinite(genIso.y), "isolated GENESIS must have finite coordinates");
for (let i = 0; i < sugDag.nodes.length; i++) {
  const a = sugDag.nodes[i]!;
  for (let j = i + 1; j < sugDag.nodes.length; j++) {
    const b = sugDag.nodes[j]!;
    const overlapX = a.x < b.x + CARD_DAG_NODE_W && a.x + CARD_DAG_NODE_W > b.x;
    const overlapY = Math.abs(a.y - b.y) < CARD_DAG_NODE_H;
    assert(
      !(overlapX && overlapY),
      `DAG node overlap between ${a.node.id}(${a.x},${a.y}) and ${b.node.id}(${b.x},${b.y})`,
    );
  }
}

// 7e2. Disconnected weakly-connected components must never interleave or overlap (bounding boxes >= 120px apart)
const compGroups = [["TERMINAL", "M1", "M2", "M3", "M4", "M5", "M6", "M7", "M8", "M9", "M10"], ["D1", "D2", "D3", "D4"], ["C1", "C2", "C3"], ["P1", "P2"]];
const discNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "completed" }),
  makeNode({ id: "ISO1", status: "ready" }),
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" }),
  ...compGroups.flat().filter(id => id !== "TERMINAL").map(id => makeNode({ id, status: "completed" })),
];
const discEdges = ([
  ["M1", "M4"], ["M2", "M4"], ["M3", "M5"], ["M4", "M6"], ["M5", "M6"], ["M5", "M7"], ["M6", "M8"], ["M7", "M9"], ["M8", "M10"], ["M9", "M10"], ["M10", "TERMINAL"],
  ["D1", "D2"], ["D1", "D3"], ["D2", "D4"], ["D3", "D4"], ["C1", "C2"], ["C2", "C3"], ["C1", "C3"], ["P1", "P2"],
] as const).map(([source, target]) => ({ source, target }));
const discDag = buildCardDagLayout(discNodes, discEdges, true);
assert(discDag.nodes.length === discNodes.length && discDag.edges.length === discEdges.length, "disconnected DAG node/edge count");
for (const e of discDag.edges) assert(discDag.byId.get(e.target)!.x > discDag.byId.get(e.source)!.x, `edge ${e.source}->${e.target} must flow L->R`);
const compBoxes = compGroups.map(ids => {
  const s = new Set(ids), pts = [
    ...ids.map(id => { const n = discDag.byId.get(id)!; return [n.x, n.x + CARD_DAG_NODE_W, n.y - CARD_DAG_NODE_H * 0.5, n.y + CARD_DAG_NODE_H * 0.5] as const; }),
    ...discDag.edges.filter(e => s.has(e.source)).flatMap(e => (e.waypoints || []).map(wp => [wp.x, wp.x + CARD_DAG_NODE_W, wp.y - 9, wp.y + 9] as const)),
  ];
  return { minX: Math.min(...pts.map(p => p[0])), maxX: Math.max(...pts.map(p => p[1])), minY: Math.min(...pts.map(p => p[2])), maxY: Math.max(...pts.map(p => p[3])) };
});
for (let i = 0; i < compBoxes.length; i++) {
  for (let j = i + 1; j < compBoxes.length; j++) {
    const a = compBoxes[i]!, b = compBoxes[j]!;
    assert(Math.max(b.minX - a.maxX, a.minX - b.maxX) >= 120 || Math.max(b.minY - a.maxY, a.minY - b.maxY) >= 120, `components ${i} and ${j} interleaved`);
  }
}
const maxCompBottom = Math.max(...compBoxes.map(b => b.maxY));
for (const id of ["GENESIS", "ISO1"]) assert(discDag.byId.get(id)!.y - CARD_DAG_NODE_H * 0.5 >= maxCompBottom + 60, `isolated ${id} below components`);

// 7f. 1,282-card skewed selberg-sieve stress test (Option A max 3 tiers + zero star collision + far dispersion)
const skewedNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "completed" }),
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "completed" }),
];
const skewedEdges: { source: string; target: string }[] = [];
const addSkewed = (id: string, parentId: string, splitDepth: number, status = "completed", rolledBack = false) => {
  skewedNodes.push(makeNode({ id, parentCardCode: parentId, splitDepth, status, splitRolledBack: rolledBack }));
  skewedEdges.push({ source: id, target: parentId });
};
// 14 top-level branches under TERMINAL
for (let i = 1; i <= 14; i++) {
  addSkewed(`P${String(i).padStart(2, "0")}`, "TERMINAL", 1);
}
// Shallow branches P01..P05 & P07..P14 get modest subtrees (~280 cards)
for (let i = 1; i <= 14; i++) {
  if (i === 6) continue;
  const pId = `P${String(i).padStart(2, "0")}`;
  const childCount = i % 3 === 0 ? 7 : 4;
  for (let j = 0; j < childCount; j++) {
    const cId = `${pId}_${j}`;
    addSkewed(cId, pId, 2);
    if (j < 2) {
      for (let m = 0; m < 3; m++) {
        addSkewed(`${cId}_${m}`, cId, 3);
      }
    }
  }
}
// Deep skewed P06 branch down to depth 16 with wide multi-level hubs + debris until exactly 1,282 cards
let hubCursor = "P06";
const deepHubs: { id: string; depth: number }[] = [{ id: "P06", depth: 1 }];
for (let d = 2; d <= 16; d++) {
  const nextHub = `${hubCursor}A`;
  addSkewed(nextHub, hubCursor, d);
  deepHubs.push({ id: nextHub, depth: d });
  hubCursor = nextHub;
}
let extraHubIdx = 0;
while (skewedNodes.length < 1282) {
  const host = deepHubs[extraHubIdx % deepHubs.length]!;
  const subHub = `H${String(extraHubIdx).padStart(3, "0")}`;
  addSkewed(subHub, host.id, host.depth + 1);
  if (skewedNodes.length >= 1282) break;
  const isRolledDebris = extraHubIdx % 17 === 0;
  for (let c = 0; c < 4 && skewedNodes.length < 1282; c++) {
    const childId = `${subHub}_P${c}`;
    addSkewed(childId, subHub, host.depth + 2, isRolledDebris && c === 3 ? "canceled" : "completed", isRolledDebris && c === 3);
    if (c < 2 && skewedNodes.length + 2 <= 1282) {
      for (let m = 0; m < 2 && skewedNodes.length < 1282; m++) {
        addSkewed(`${childId}_M${m}`, childId, host.depth + 3, isRolledDebris ? "canceled" : "completed", isRolledDebris);
      }
    }
  }
  extraHubIdx++;
}
assert(skewedNodes.length === 1282, `expected 1282 skewed nodes, got ${skewedNodes.length}`);
const expectedLiveSkewedCount = skewedNodes.filter((n) => !(n.status === "canceled" || (n.status === "error" && Boolean(n.splitRolledBack)))).length;
const skewedBodies = buildGalaxyBodies(skewedNodes, skewedEdges);
assert(
  skewedBodies.length === expectedLiveSkewedCount,
  `expected ${expectedLiveSkewedCount} live bodies for 1282 cards, got ${skewedBodies.length}`,
);
for (const b of skewedBodies) {
  assert(b.tier >= 0 && b.tier <= 3, `skewed body ${b.id} exceeded max 3 tiers: tier=${b.tier}`);
}
const skewedLiveStars = skewedBodies.filter((b) => b.tier === 1 && b.visualKind === "star");
assert(
  skewedLiveStars.length >= 120,
  `expected >= 120 promoted sector stars in 1282-card skewed galaxy, got ${skewedLiveStars.length}`,
);
const supergiants = skewedLiveStars.filter((s) => s.isSupergiant);
assert(
  supergiants.length >= 3 && supergiants.length <= 16,
  `expected 3..16 supergiant beacon stars, got ${supergiants.length}`,
);
const maxStarBaseR = Math.max(...skewedLiveStars.map((s) => s.baseR));
const minStarBaseR = Math.min(...skewedLiveStars.map((s) => s.baseR));
assert(
  maxStarBaseR > minStarBaseR * 2.4,
  `expected >2.4x supergiant vs dwarf radius contrast, got max=${maxStarBaseR.toFixed(2)}, min=${minStarBaseR.toFixed(2)}`,
);
const bulgeStars = skewedLiveStars.filter((s) => s.orbitR < 420);
assert(
  bulgeStars.length >= 25,
  `expected >= 25 dense galactic core bulge stars (orbitR < 420), got ${bulgeStars.length}`,
);
assert(skewedLiveStars.some((s) => Math.abs(s.orbitY ?? 0) > 10), "3D galactic core bulge must include vertical Y thickness (|orbitY| > 10)");
const closeSpread = { planetFarT: 0, moonFarT: 0 };
const farSpread = { planetFarT: 1, moonFarT: 1 };
const worldT0 = evaluateWorldPositions(skewedBodies, 0, closeSpread);
const quads = [0, 0, 0, 0];
for (const s of skewedLiveStars) {
  const p = worldT0.get(s.id)!;
  const qi = (p[0] >= 0 ? 0 : 1) + (p[2] >= 0 ? 0 : 2);
  quads[qi] = (quads[qi] ?? 0) + 1;
}
const minPerQuad = Math.floor(skewedLiveStars.length * 0.15);
for (let q = 0; q < 4; q++) {
  assert(
    quads[q]! >= minPerQuad,
    `4-quadrant symmetry violated (lopsided galaxy): quad[${q}]=${quads[q]} < ${minPerQuad} (all=${quads.join(",")})`,
  );
}
let checkedPlanetDisp = 0;
let checkedMoonDisp = 0;
for (const b of skewedBodies) {
  if (b.tier === 2 && b.visualKind === "planet") {
    assert(
      effectiveOrbitRadius(b, farSpread) > effectiveOrbitRadius(b, closeSpread),
      `far dispersion must expand tier-2 planet ${b.id}`,
    );
    checkedPlanetDisp++;
  } else if (b.tier === 3) {
    assert(
      effectiveOrbitRadius(b, farSpread) > effectiveOrbitRadius(b, closeSpread),
      `far dispersion must expand tier-3 moon ${b.id}`,
    );
    checkedMoonDisp++;
  }
}
assert(checkedPlanetDisp > 0 && checkedMoonDisp > 0, "must verify far dispersion on both planets and moons");
for (const t of [0, 47.3, 211.9]) {
  for (const sp of [closeSpread, farSpread]) {
    const world = evaluateWorldPositions(skewedBodies, t, sp);
    assert(world.size === expectedLiveSkewedCount, `evaluateWorldPositions lost bodies at t=${t}`);
    for (const [id, p] of world.entries()) {
      assert(p.every((v) => Number.isFinite(v)), `non-finite coordinate for ${id} at t=${t}`);
    }
    for (let i = 0; i < skewedLiveStars.length; i++) {
      const pi = world.get(skewedLiveStars[i]!.id)!;
      for (let j = i + 1; j < skewedLiveStars.length; j++) {
        const pj = world.get(skewedLiveStars[j]!.id)!;
        const d = Math.hypot(pi[0] - pj[0], pi[1] - pj[1], pi[2] - pj[2]);
        const minReq =
          skewedLiveStars[i]!.isSupergiant || skewedLiveStars[j]!.isSupergiant ? 70 : 56;
        assert(
          d >= minReq,
          `star collision/overlap at t=${t}: ${skewedLiveStars[i]!.id} vs ${skewedLiveStars[j]!.id} dist=${d.toFixed(1)} < ${minReq}`,
        );
      }
    }
  }
}

// 7g. Live completed subtree under a rolled-back canceled ancestor must NEVER be hidden as debris
const rolledNodes: ProgressNode[] = [
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "completed" }),
  makeNode({ id: "P06", parentCardCode: "TERMINAL", status: "completed", splitDepth: 1 }),
  makeNode({ id: "P06_ROLLED", parentCardCode: "P06", status: "canceled", splitRolledBack: true, splitDepth: 2 }),
  makeNode({ id: "P06_LIVE_HUB", parentCardCode: "P06_ROLLED", status: "completed", splitDepth: 3 }),
  makeNode({ id: "P06_LIVE_SUB1", parentCardCode: "P06_LIVE_HUB", status: "completed", splitDepth: 4 }),
  makeNode({ id: "P06_LIVE_SUB2", parentCardCode: "P06_LIVE_HUB", status: "completed", splitDepth: 4 }),
  makeNode({ id: "P06_LIVE_SUB3", parentCardCode: "P06_LIVE_HUB", status: "completed", splitDepth: 4 }),
  makeNode({ id: "P06_LIVE_LEAF1", parentCardCode: "P06_LIVE_SUB1", status: "completed", splitDepth: 5 }),
  makeNode({ id: "P06_LIVE_LEAF2", parentCardCode: "P06_LIVE_SUB1", status: "completed", splitDepth: 5 }),
  makeNode({ id: "P06_LIVE_LEAF3", parentCardCode: "P06_LIVE_SUB1", status: "completed", splitDepth: 5 }),
];
const rolledBodies = buildGalaxyBodies(rolledNodes, []);
const rolledById = new Map(rolledBodies.map((b) => [b.id, b]));
const liveCompletedOut = rolledBodies.filter((b) => b.node?.status === "completed");
assert(
  liveCompletedOut.length === 9,
  `expected all 9 live completed cards to remain visible, got ${liveCompletedOut.length}`,
);
assert(rolledById.get("P06_ROLLED") === undefined, "canceled ancestor itself must be excluded from 3D bodies");
assert(rolledById.get("P06_LIVE_HUB")?.visualKind === "star", "live completed hub under canceled ancestor must re-parent and promote to a live star");

// 7h. Deep & Wide SPEC Subtree Collision-Free Layout & Tiered Ring Grading (FA02F regression)
const specHeavyNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "completed" }),
  makeNode({ id: "TERMINAL", cardKind: "TERMINAL", status: "blocked" }),
  makeNode({ id: "FA01", cardKind: "SPEC", status: "completed", parentCardCode: "GENESIS", splitDepth: 1 }),
  makeNode({ id: "FA02", cardKind: "SPEC", status: "blocked", parentCardCode: "GENESIS", splitDepth: 1 }),
  makeNode({ id: "FA03", cardKind: "SPEC", status: "blocked", parentCardCode: "GENESIS", splitDepth: 1 }),
  // Give FA01 two SPEC children (< 5 siblings) and FA01A two leaf SPEC moons (< 3 children) so FA01A stays Tier-2 with Tier-3 moons
  makeNode({ id: "FA01A", cardKind: "SPEC", status: "completed", parentCardCode: "FA01", splitDepth: 2 }),
  makeNode({ id: "FA01B", cardKind: "SPEC", status: "completed", parentCardCode: "FA01", splitDepth: 2 }),
  makeNode({ id: "FA01A_M1", cardKind: "SPEC", status: "completed", parentCardCode: "FA01A", splitDepth: 3 }),
  makeNode({ id: "FA01A_M2", cardKind: "SPEC", status: "active", parentCardCode: "FA01A", splitDepth: 3 }),
];
// Give FA02 12 SPEC children (FA02A..FA02L), FA02F deep SPEC subtree, and FA02A 10 leaf moons
for (const ch of ["A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L"]) {
  specHeavyNodes.push(
    makeNode({
      id: `FA02${ch}`,
      cardKind: "SPEC",
      status: ch === "F" ? "blocked" : "completed",
      parentCardCode: "FA02",
      splitDepth: 2,
    }),
  );
}
for (let m = 1; m <= 10; m++) {
  specHeavyNodes.push(
    makeNode({
      id: `FA02A_M${m}`,
      cardKind: "SPEC",
      status: "completed",
      parentCardCode: "FA02A",
      splitDepth: 3,
    }),
  );
}
// Deep SPEC chain under FA02F (mirrors FA02FB / FA02FP -> FA02FPR -> FA02FPRL/M/R / FA02FFG / FA02FFR)
specHeavyNodes.push(
  makeNode({ id: "FA02FB", cardKind: "SPEC", status: "completed", parentCardCode: "FA02F", splitDepth: 3 }),
  makeNode({ id: "FA02FP", cardKind: "SPEC", status: "blocked", parentCardCode: "FA02F", splitDepth: 3 }),
  makeNode({ id: "FA02FPR", cardKind: "SPEC", status: "active", parentCardCode: "FA02FP", splitDepth: 4 }),
  makeNode({ id: "FA02FPRL", cardKind: "SPEC", status: "active", parentCardCode: "FA02FPR", splitDepth: 5 }),
  makeNode({ id: "FA02FPRM", cardKind: "SPEC", status: "completed", parentCardCode: "FA02FPR", splitDepth: 5 }),
  makeNode({ id: "FA02FPRR", cardKind: "SPEC", status: "completed", parentCardCode: "FA02FPR", splitDepth: 5 }),
  makeNode({ id: "FA02FFG", cardKind: "SPEC", status: "completed", parentCardCode: "FA02F", splitDepth: 3 }),
  makeNode({ id: "FA02FFR", cardKind: "SPEC", status: "completed", parentCardCode: "FA02F", splitDepth: 3 }),
);
const specHeavyBodies = buildGalaxyBodies(specHeavyNodes, []);
const specHeavyById = new Map(specHeavyBodies.map((b) => [b.id, b]));
assert(specHeavyBodies.length === specHeavyNodes.length, `all live SPEC nodes must render, got ${specHeavyBodies.length}/${specHeavyNodes.length}`);
const fa02Body = specHeavyById.get("FA02")!;
const fa02ABody = specHeavyById.get("FA02A")!;
const fa02FBody = specHeavyById.get("FA02F")!;
const fa02BBody = specHeavyById.get("FA02B")!;
const fa01ABody = specHeavyById.get("FA01A")!;
const fa01AM1Body = specHeavyById.get("FA01A_M1")!;
const fa02FPRLBody = specHeavyById.get("FA02FPRL")!;
assert(fa02Body.tier === 1 && fa02Body.ringStyle === 2 && fa02Body.hasRing === true, "Tier-1 SPEC FA02 must have dual astrolabe rings (ringStyle=2)");
assert(fa02ABody.tier === 1 && fa02ABody.ringStyle === 2, `wide SPEC hub FA02A (10 children) must promote to Tier-1 sanctum, got tier=${fa02ABody.tier}`);
assert(fa02FBody.tier === 1 && fa02FBody.ringStyle === 2, `deep SPEC hub FA02F must promote to Tier-1 sanctum, got tier=${fa02FBody.tier}`);
assert(
  fa02BBody.tier === 2 && fa02BBody.ringStyle === 1 && fa02BBody.hasRing === true && fa02BBody.baseR / fa02Body.baseR <= 0.25,
  `Tier-2 SPEC child must use slim single ring (ringStyle=1) & <=0.25x radius ratio, got ringStyle=${fa02BBody.ringStyle}, ratio=${(fa02BBody.baseR / fa02Body.baseR).toFixed(3)}`,
);
assert(
  fa01ABody.tier === 2 && fa01ABody.ringStyle === 1 && fa01AM1Body.tier === 3 && fa01AM1Body.ringStyle === 0 && fa01AM1Body.hasRing === false,
  `FA01A must remain Tier-2 (ringStyle=1) with ringless Tier-3 SPEC moon FA01A_M1 (ringStyle=0), got FA01A(t=${fa01ABody.tier},rs=${fa01ABody.ringStyle}) M1(t=${fa01AM1Body.tier},rs=${fa01AM1Body.ringStyle})`,
);
const tier3SpecBodies = specHeavyBodies.filter((b) => b.tier === 3);
assert(tier3SpecBodies.length >= 2, "expected Tier-3 leaf SPEC moons in heavy tree");
for (const m of tier3SpecBodies) {
  assert(m.ringStyle === 0 && m.hasRing === false, `Tier-3 moon ${m.id} must be ringless (ringStyle=0, hasRing=false)`);
}
assert(fa02FPRLBody.tier <= 3, `deep SPEC leaf FA02FPRL exceeded tier 3: ${fa02FPRLBody.tier}`);
// Strict zero physical overlap across EVERY pair of bodies (including rings!) at multiple timestamps
for (const t of [0, 31.4, 173.8]) {
  const world = evaluateWorldPositions(specHeavyBodies, t, closeSpread);
  for (let i = 0; i < specHeavyBodies.length; i++) {
    const bi = specHeavyBodies[i]!;
    const pi = world.get(bi.id)!;
    const ei =
      bi.visualKind === "blackhole" || bi.visualKind === "whitehole"
        ? bi.baseR * 2.2
        : bodyVisualExtent(bi.baseR, bi.visualKind, bi.ringStyle ?? 0, bi.hasRing);
    for (let j = i + 1; j < specHeavyBodies.length; j++) {
      const bj = specHeavyBodies[j]!;
      const pj = world.get(bj.id)!;
      const ej =
        bj.visualKind === "blackhole" || bj.visualKind === "whitehole"
          ? bj.baseR * 2.2
          : bodyVisualExtent(bj.baseR, bj.visualKind, bj.ringStyle ?? 0, bj.hasRing);
      const d = Math.hypot(pi[0] - pj[0], pi[1] - pj[1], pi[2] - pj[2]);
      assert(
        d > ei + ej,
        `physical overlap in SPEC tree at t=${t}: ${bi.id}(tier=${bi.tier},ext=${ei.toFixed(2)}) vs ${bj.id}(tier=${bj.tier},ext=${ej.toFixed(2)}) dist=${d.toFixed(2)} <= ${(ei + ej).toFixed(2)}`,
      );
    }
  }
}

// 8. WebGL2 shaders syntax sanity (#version 300 es + balanced braces + zero fake skybox star dots)
const shaderEntries = Object.entries(SHADER_SOURCES);
assert(shaderEntries.length === 15, "missing WebGL2 shader stages");
assert(!("COSMIC_ORIGIN_FS" in SHADER_SOURCES) && !("TIME_SLICE_FS" in SHADER_SOURCES) && !("TIME_SLICE_VS" in SHADER_SOURCES), "no origin billboard or sky slices");
assert(SHADER_SOURCES.BULK_STRATA_FS.includes("fwidth("), "strata need derivative antialiasing");
for (const [name, src] of shaderEntries) {
  assert(src.includes("acesToneMap(") === (name === "COMPOSITE_FS"), "only the composite may tone map " + name);
}
assert(!SHADER_SOURCES.SKYBOX_FS.includes("cell1") && !SHADER_SOURCES.SKYBOX_FS.includes("220.0"), "SKYBOX_FS must not draw procedural white background dots");
assert(
  !SHADER_SOURCES.PLANET_FS.includes("sdOctahedron") && !SHADER_SOURCES.PLANET_FS.includes("calcOctNormal"),
  "PLANET_FS must replace crude octahedron SDF with gilded astrolabe planet rendering",
);
assert(
  SHADER_SOURCES.PLANET_FS.includes("planetRingShadow") &&
    SHADER_SOURCES.PLANET_FS.includes("ringN2") &&
    SHADER_SOURCES.PLANET_FS.includes("uRingStyle"),
  "PLANET_FS must include tiered uRingStyle dual-ring astrolabe planet rendering with soft planet-ring shadow",
);
for (const [name, src] of shaderEntries) {
  assert(src.trimStart().startsWith("#version 300 es"), `${name} must start with #version 300 es`);
  let depth = 0;
  for (const ch of src) {
    if (ch === "{") depth++;
    else if (ch === "}") depth--;
    assert(depth >= 0, `${name} has unmatched '}'`);
  }
  assert(depth === 0, `${name} has unbalanced braces: depth=${depth}`);
}

// 9. Design hygiene (zero banned AI-slop tokens in frontend/client/) & dist production integrity
const bannedTokens = ["#38BDF8", "#F5B749", "#050810", "#060910", "#080C14", "#0A0F19", "#0B101A", "#090D16", "linear-gradient(90deg"];
const clientDir = resolve(import.meta.dir, "../client");
function walkFiles(dir: string): string[] {
  const out: string[] = [];
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) out.push(...walkFiles(full));
    else out.push(full);
  }
  return out;
}
for (const file of walkFiles(clientDir)) {
  const content = readFileSync(file, "utf8");
  for (const tok of bannedTokens) {
    assert(
      !content.toUpperCase().includes(tok.toUpperCase()),
      `banned AI-slop token '${tok}' found in ${file}`,
    );
  }
  if (file.endsWith(".ts") || file.endsWith(".tsx")) {
    assert(
      !/\b(?:window\.)?(?:confirm|prompt|alert)\s*\(/.test(content),
      `native browser dialog (confirm/prompt/alert) found in ${file}; use DialogHost instead`,
    );
  }
}

// 9b. Automated CSS Class Completeness Gate (0 undefined static classes in frontend/client/**/*.tsx)
const stylesCss = readFileSync(join(clientDir, "styles.css"), "utf8");
const definedClasses = new Set<string>();
for (const file of walkFiles(clientDir)) {
  if (!file.endsWith(".css")) continue;
  const cssSrc = readFileSync(file, "utf8");
  for (const m of cssSrc.matchAll(/\.([a-zA-Z_-][a-zA-Z0-9_-]*)/g)) {
    definedClasses.add(m[1]!);
  }
}
const missingCssByFile: string[] = [];
for (const file of walkFiles(clientDir)) {
  if (!file.endsWith(".tsx")) continue;
  const src = readFileSync(file, "utf8");
  const missing = new Set<string>();
  for (const m of src.matchAll(/className=(?:"([^"]+)"|\{`([^`]+)`\})/g)) {
    const raw = (m[1] || m[2] || "").replace(/\$\{[^}]*\}/g, " ");
    for (const tok of raw.split(/\s+/)) {
      if (!tok || tok.endsWith("-") || tok.startsWith("-")) continue;
      if (!definedClasses.has(tok)) missing.add(tok);
    }
  }
  if (missing.size > 0) {
    missingCssByFile.push(`${file}: ${[...missing].sort().join(", ")}`);
  }
}
assert(
  missingCssByFile.length === 0,
  `undefined CSS classes detected:\n${missingCssByFile.join("\n")}`,
);

// 9c. SlidingTabs lifecycle regression check: transition activation must depend strictly on [inset.ready]
const formControlsSrc = readFileSync(join(clientDir, "FormControls.tsx"), "utf8");
assert(
  /useEffect\(\(\)\s*=>\s*\{[\s\S]*?if\s*\(!inset\.ready\)[\s\S]*?setAnimated\(true\)[\s\S]*?\},\s*\[inset\.ready\]\)/.test(
    formControlsSrc,
  ),
  "SlidingTabs must activate transitions in a dedicated useEffect keyed strictly by [inset.ready]",
);
assert(
  !formControlsSrc.includes("mountedRef"),
  "SlidingTabs must not couple mountedRef + cancelAnimationFrame inside an items-dependent useLayoutEffect",
);

// 9d. liveDuration formatter checks for MissionControlView live ticking timers
assert(liveDuration(0) === "0 秒", `liveDuration(0) mismatch: ${liveDuration(0)}`);
assert(liveDuration(65) === "1 分 5 秒", `liveDuration(65) mismatch: ${liveDuration(65)}`);
assert(liveDuration(3661) === "1 小时 1 分 1 秒", `liveDuration(3661) mismatch: ${liveDuration(3661)}`);
assert(liveDuration(90061) === "1 天 1 小时 1 分 1 秒", `liveDuration(90061) mismatch: ${liveDuration(90061)}`);
assert(liveDuration(null) === "—", `liveDuration(null) mismatch: ${liveDuration(null)}`);
assert(liveDuration(-5) === "—", `liveDuration(-5) mismatch: ${liveDuration(-5)}`);

// 9e. 2D graph click-swallowing regression check (no eager setPointerCapture inside pointerdown) & Canvas DAG check
const cardDagCanvasSrc = readFileSync(join(clientDir, "cosmos/CardDagCanvas.tsx"), "utf8");
const leanSpectralSrc = readFileSync(join(clientDir, "lean/LeanSpectralGraph2D.tsx"), "utf8");
const pointerGesturesSrc = readFileSync(join(clientDir, "pointerGestures.ts"), "utf8");
const cardDownBody = cardDagCanvasSrc.match(/const onPointerDown =[\s\S]*?\n  \};/)?.[0] || "";
const leanDownBody = leanSpectralSrc.match(/const onDown = [^\n;]+;/)?.[0] || "";
const pgDownBody = pointerGesturesSrc.match(/pointerDown\([\s\S]*?\n    \},/)?.[0] || "";
assert(cardDagCanvasSrc.includes("<canvas"), "CardDagCanvas must render 2D card DAG via HTML5 <canvas>");
assert(cardDownBody.length > 0 && !cardDownBody.includes("setPointerCapture"), "CardDagCanvas onPointerDown must not eagerly call setPointerCapture (swallows clicks)");
assert(leanSpectralSrc.includes("<canvas"), "LeanSpectralGraph2D must render 2D module graph via HTML5 <canvas>");
assert(leanDownBody.length > 0 && !leanDownBody.includes("setPointerCapture"), "LeanSpectralGraph2D onDown must not eagerly call setPointerCapture (swallows clicks)");
assert(pgDownBody.length > 0 && !pgDownBody.includes("setPointerCapture"), "pointerGestures.createPanZoom2DController pointerDown must not eagerly call setPointerCapture");

// 9f. Semantic tone mappers (CardDossierDrawer reads feedbackId/feedbackKind/feedbackReason directly from API)
assert(feedbackKindTone("INVALID_STATEMENT") === "danger", "INVALID_STATEMENT must map to danger");
assert(feedbackKindTone("GIVE_UP", "TOO_HARD") === "warn", "GIVE_UP/TOO_HARD must map to warn");
assert(feedbackKindTone("GIVE_UP", "OTHER") === "muted", "GIVE_UP/OTHER must map to muted");
assert(feedbackKindTone("HUMAN_NOTE", "APPROVED") === "ok", "HUMAN_NOTE/APPROVED must map to ok");
assert(feedbackReasonTone("SPLIT_ROLLED_BACK") === "danger", "SPLIT_ROLLED_BACK must map to danger");
assert(feedbackReasonTone("TARGET_REPAIRED") === "ok", "TARGET_REPAIRED must map to ok");
assert(sessionStateTone("completed") === "ok", "completed session must map to ok");
assert(sessionStateTone("active") === "info", "active session must map to info");
assert(sessionStateTone("aborted") === "muted", "aborted session must map to muted");
assert(
  jobStateTone("failed") === "danger" &&
    jobStateTone("passed") === "ok" &&
    jobStateLabel("passed", "ACCEPTANCE") === "已集成" &&
    jobStateLabel("passed", "LEAN") === "诊断通过" &&
    jobStateLabel("passed") === "已通过" &&
    sessionStatusLabel("active", "CHECK", "running") === "诊断中" &&
    sessionStatusLabel("active", "LEAN", "queued") === "诊断排队中" &&
    sessionStatusLabel("active", "ACCEPTANCE", "queued") === "验收排队中" &&
    sessionStatusLabel("active", "ACCEPTANCE", "running") === "正式验收中" &&
    sessionStatusLabel("active", null, null) === "实现中" &&
    sessionStatusTone("active") === "info" &&
    sessionStatusTone("active", "LEAN", "queued") === "warn" &&
    sessionStatusTone("active", "LEAN", "running") === "violet" &&
    sessionStatusTone("active", "CHECK", "dispatching") === "violet" &&
    sessionStatusTone("active", "ACCEPTANCE", "queued") === "warn" &&
    sessionStatusTone("active", "ACCEPTANCE", "running") === "ok" &&
    sessionStatusTone("aborted") === "muted",
  "job state tones and labels",
);

// 9g. Rules-of-Hooks guard: no component-level `  if (...) return null;` followed by a top-level hook call
for (const file of walkFiles(clientDir)) {
  if (!file.endsWith(".tsx")) continue;
  const lines = readFileSync(file, "utf8").split("\n");
  for (let i = 0; i < lines.length; i++) {
    if (/^  if\s*\([^)]*\)\s*return\s+null\s*;/.test(lines[i]!)) {
      for (let j = i + 1; j < lines.length; j++) {
        if (/^(?:export\s+)?function\s+/.test(lines[j]!)) break;
        if (/^  (?:const\s+[^=]+=\s*)?use(?:State|Effect|LayoutEffect|Memo|Callback|Ref|Id|Context|Reducer)\s*[<(]/.test(lines[j]!)) {
          throw new Error(
            `Rules-of-Hooks violation in ${file}:${j + 1}: hook call after component-level early return at line ${i + 1}`,
          );
        }
      }
    }
  }
}

// 9h. Design hygiene: forbid thick directional solid accent stripes (AI callout left/top bars) in styles.css
assert(
  !/border-(?:left|top|right|bottom)(?:-width)?:\s*[2-9]\d*px/.test(stylesCss),
  "styles.css must not use thick (>=2px) directional accent-stripe borders",
);
assert(
  !stylesCss.includes("border-left-color:"),
  "styles.css must not use border-left-color accent stripes",
);
// 9i. Cascade order guard: .vlm-* primitives MUST stay declared before base layout, responsive, and .vl-lb-* rules
const vlmPrimitivesPos = stylesCss.indexOf("Unified Mineral Editorial Primitives (.vlm-*)");
assert(
  vlmPrimitivesPos > 0 &&
    vlmPrimitivesPos < stylesCss.indexOf(".vl-main-workspace") &&
    vlmPrimitivesPos < stylesCss.indexOf(".vl-topbar-cta") &&
    vlmPrimitivesPos < stylesCss.indexOf("/* === Responsive Breakpoints === */") &&
    vlmPrimitivesPos < stylesCss.indexOf(".vl-lb-root"),
  ".vlm-* primitives in styles.css must appear before .vl-main-workspace, .vl-topbar-cta, Responsive Breakpoints, and .vl-lb-root",
);
// 9j. Per-view CSS token hygiene: no --vl-m-* redeclaration and no hardcoded copies of shared mineral palette tokens
const sharedMineralTokenRe =
  /(?:^|[;{]\s*)(--(?:vl-m-[a-z0-9-]+|[a-z0-9]+-(?:celadon|jade|ochre|cinnabar|plum|ink|ink-2|muted|line|line-strong|wash|card-bg|cta-bg|cta-fg|pop-bg|pop-shadow)(?:-(?:bg|hover))?))\s*:\s*([^;{}]+)/gim;
const duplicateTokenViolations: string[] = [];
for (const file of walkFiles(clientDir)) {
  if (!file.endsWith(".css") || file.endsWith("/styles.css") || file.endsWith("\\styles.css")) continue;
  const cssSrc = readFileSync(file, "utf8");
  for (const m of cssSrc.matchAll(sharedMineralTokenRe)) {
    const prop = m[1]!;
    const val = m[2]!.trim();
    if (prop.startsWith("--vl-m-") || !/^var\(--vl-m-[a-z0-9-]+\)$/.test(val)) {
      duplicateTokenViolations.push(`${file}: ${prop}: ${val}`);
    }
  }
}
assert(
  duplicateTokenViolations.length === 0,
  `per-view CSS must reuse var(--vl-m-*) from styles.css instead of redeclaring mineral palette tokens:\n${duplicateTokenViolations.join("\n")}`,
);

const distIndexPath = resolve(import.meta.dir, "../dist/index.html");
assert(existsSync(distIndexPath), "frontend/dist/index.html must exist");
const distIndex = readFileSync(distIndexPath, "utf8");
assert(distIndex.includes("<title>Voirilean"), "dist/index.html must include Voirilean title");
const distChunksDir = resolve(import.meta.dir, "../dist/chunks");
if (existsSync(distChunksDir)) {
  for (const chunk of readdirSync(distChunksDir)) {
    assert(!chunk.toLowerCase().includes("development"), `unexpected development chunk in dist: ${chunk}`);
  }
}

// 10. Verify REBUILD & buildCache UI surfaces exist and stay type-safe
const projectListSrc = readFileSync(resolve(clientDir, "admin/ProjectListView.tsx"), "utf8");
const settingsTabSrc = readFileSync(resolve(clientDir, "admin/ProjectSettingsTab.tsx"), "utf8");
const missionSrc = readFileSync(resolve(clientDir, "mission/MissionControlView.tsx"), "utf8");
const schemaSrc = readFileSync(resolve(clientDir, "schema.ts"), "utf8");
assert(schemaSrc.includes('"REBUILD"'), "JobKind in schema.ts must include REBUILD");
assert(schemaSrc.includes("interface ProjectBuildCacheStatus"), "schema.ts must define ProjectBuildCacheStatus");
assert(projectListSrc.includes("重编译预热") && projectListSrc.includes("buildCache"), "ProjectListView must expose rebuild button and cache badge");
assert(settingsTabSrc.includes("一键重编译校验 + 预热缓存") && settingsTabSrc.includes("强制全量重编"), "ProjectSettingsTab must expose rebuild and clean-rebuild controls");
assert(missionSrc.includes("if (!j.sessionId) continue;"), "MissionControlView must guard null sessionId for REBUILD jobs");

// 11. Verify Dispatch Center CSS border hygiene, DispatchCardIcons helpers & progress percent formatting
const dispatchCssSrc = readFileSync(resolve(clientDir, "mission/dispatchCenter.css"), "utf8");
const dispatchJobsCssSrc = readFileSync(resolve(clientDir, "mission/dispatchJobs.css"), "utf8");
assert(
  !/border-(?:left|top|right|bottom)(?:-width)?:\s*[2-9]\d*px/.test(dispatchCssSrc) &&
    !/border-(?:left|top|right|bottom)(?:-width)?:\s*[2-9]\d*px/.test(dispatchJobsCssSrc),
  "dispatchCenter.css and dispatchJobs.css must not use thick (>=2px) directional accent-stripe borders",
);
assert(
  formatCompactElapsed(42) === "42s" &&
    formatCompactElapsed(3264) === "54m 24s" &&
    formatCompactElapsed(12785) === "3h 33m" &&
    formatCompactElapsed(93600) === "1d 2h" &&
    formatCompactElapsed(null) === "—",
  "formatCompactElapsed must format seconds, minutes, hours, days, and null cleanly",
);
assert(
  inferModelFamily("anthropic/claude-sonnet-4") === "claude" &&
    inferModelFamily("gpt-5.3-codex") === "openai" &&
    inferModelFamily("gemini-3-pro") === "gemini" &&
    inferModelFamily("deepseek-reasoner") === "deepseek" &&
    inferModelFamily("kimi-k2") === "kimi" &&
    inferModelFamily("qwen3-coder") === "qwen" &&
    inferModelFamily("glm-4.5") === "glm" &&
    inferModelFamily(null) === "external",
  "inferModelFamily must classify known model families and fallback to external",
);
assert(
  formatModelShort("anthropic/claude-sonnet-4", "high") === "claude-sonnet-4 · high" &&
    formatModelShort("gpt-5.3-codex", "off") === "gpt-5.3-codex" &&
    formatModelShort(null) === "外部工作区",
  "formatModelShort must strip vendor prefix and hide off reasoning effort",
);
const accStatus = resolveDispatchCardStatus(
  "active",
  { kind: "ACCEPTANCE", state: "running", phase: "compiling" },
  { label: "编译主库", pct: 68, countText: "142 / 210 (68%)" },
);
const queuedStatus = resolveDispatchCardStatus(
  "active",
  { kind: "CHECK", state: "queued", phase: "queued" },
  { label: "排队等待", pct: 8 },
);
const idleStatus = resolveDispatchCardStatus("active", null, null);
const splitStatus = resolveDispatchCardStatus("active", { kind: "SPLIT_TYPECHECK", state: "queued", phase: "queued" }, null);
assert(
  accStatus.tone === "ochre" && accStatus.ringMode === "progress" && accStatus.pct === 68 &&
    queuedStatus.ringMode === "queued" && queuedStatus.pct === null &&
    splitStatus.tone === "plum" && splitStatus.ringMode === "queued" &&
    idleStatus.tone === "jade" && idleStatus.ringMode === "active",
  "resolveDispatchCardStatus must map acceptance/split/queued/idle claims to accurate ring modes and tones",
);
assert(
  resolveExecutionBandTone({ kind: "ACCEPTANCE", state: "queued", phase: "queued", activeStepLabel: "排队等待" }) === "muted" &&
    resolveExecutionBandTone({ kind: "CHECK", state: "running", phase: "source_check", activeStepLabel: "源码安全检查" }) === "sage" &&
    resolveExecutionBandTone({ kind: "CHECK", state: "running", phase: "syncing", activeStepLabel: "同步源码" }) === "sage" &&
    resolveExecutionBandTone({ kind: "CHECK", state: "running", phase: "seeding", activeStepLabel: "同步构建缓存" }) === "plum" &&
    resolveExecutionBandTone({ kind: "CHECK", state: "running", phase: "compiling", activeStepLabel: "目标文件编译" }) === "celadon" &&
    resolveExecutionBandTone({ kind: "ACCEPTANCE", state: "running", phase: "full_build", activeStepLabel: "编译主库与目标契约" }) === "ochre" &&
    resolveExecutionBandTone({ kind: "ACCEPTANCE", state: "running", phase: "axiom_audit", activeStepLabel: "显式公理审计" }) === "jade",
  "resolveExecutionBandTone must assign distinct mineral tones to each execution stage",
);
assert(computeProgressPercent(0, 5) === 0 && formatProgressPercent(0) === "0%", "0/5 must format as 0%");
assert(computeProgressPercent(1, 5) === 20 && formatProgressPercent(20) === "20%", "1/5 must format as 20%");
assert(computeProgressPercent(1, 3) === 33.3 && formatProgressPercent(33.3) === "33.3%", "1/3 must format as 33.3%");
assert(computeProgressPercent(8686, 8687) === 99.9 && formatProgressPercent(99.9) === "99.9%", "8686/8687 must cap at 99.9%");
assert(computeProgressPercent(1999, 2000) === 99.9, "1999/2000 must cap at 99.9% instead of rounding to 100%");
assert(computeProgressPercent(8687, 8687) === 100 && formatProgressPercent(100) === "100%", "8687/8687 must reach 100%");

// 12. Verify drawer CSS border hygiene & admin TERMINAL rollback-to-GENESIS controls
const cardDossierSrc = readFileSync(resolve(clientDir, "dossier/CardDossierDrawer.tsx"), "utf8");
const cardDossierCssSrc = readFileSync(resolve(clientDir, "dossier/cardDossier.css"), "utf8");
const jobDetailCssSrc = readFileSync(resolve(clientDir, "mission/jobDetail.css"), "utf8");
assert(
  !/border-(?:left|top|right|bottom)(?:-width)?:\s*[2-9]\d*px/.test(cardDossierCssSrc) &&
    !cardDossierCssSrc.includes("border-left-color:") &&
    !/border-(?:left|top|right|bottom)(?:-width)?:\s*[2-9]\d*px/.test(jobDetailCssSrc) &&
    !jobDetailCssSrc.includes("border-left-color:"),
  "cardDossier.css and jobDetail.css must not use thick (>=2px) directional accent-stripe borders",
);
const cardsTabSrc = readFileSync(resolve(clientDir, "admin/CardsTab.tsx"), "utf8");
assert(
  cardDossierSrc.includes("canRollbackToGenesis") && cardDossierSrc.includes('handleRollback("rollback_to_genesis")') && cardDossierSrc.includes("退回 GENESIS"),
  "CardDossierDrawer must expose rollback_to_genesis control for non-voided TERMINAL cards",
);
assert(
  cardsTabSrc.includes("canRollbackTerminal") && cardsTabSrc.includes('"rollback_to_genesis"') && cardsTabSrc.includes("退回 GENESIS"),
  "CardsTab must expose rollback_to_genesis control for non-voided TERMINAL cards",
);
const practicalViewsSrc = readFileSync(resolve(clientDir, "cosmos/CardPracticalViews.tsx"), "utf8");
assert(
  practicalViewsSrc.includes("const [showDebris, setShowDebris] = useState(true);") &&
    practicalViewsSrc.includes('if (next === "all" || next === "error" || next === "canceled")'),
  "CardPracticalViews must show all card statuses (including canceled/rolled-back) by default when '全部' is selected",
);

// 13. Verify decoupled live /api/operations + server-filtered Slice /api/operations/history & /api/agent/runs infinite-scroll wiring
assert(
  schemaSrc.includes("activeJobs: OpsJobRow[];") &&
    schemaSrc.includes("finishedJobsCount: number;") &&
    schemaSrc.includes("interface AgentRunsPageResponse") &&
    !schemaSrc.includes("recentJobs: Slice<OpsJobRow>") &&
    !schemaSrc.includes("formalRecent") &&
    !missionSrc.includes("formalRecent") &&
    !missionSrc.includes("ordinaryRecent") &&
    !missionSrc.includes("MAX_AUTO_FILL_PAGES"),
  "OperationsSnapshot, AgentRunsPageResponse, and MissionControlView must use decoupled server-filtered Slice endpoints without legacy shims",
);
assert(
  missionSrc.includes("fetchOperationsHistory") && missionSrc.includes("fetchAgentRunsPage"),
  "MissionControlView must wire fetchOperationsHistory and fetchAgentRunsPage",
);

// 14. Verify Batch 3A DTO consolidation, Slice leaderboard, direct session lookup & Cosmos file view removal
const navSrc = readFileSync(resolve(clientDir, "navigation.ts"), "utf8");
const adminPanelSrc = readFileSync(resolve(clientDir, "AdminPanel.tsx"), "utf8");
const leaderboardSrc = readFileSync(resolve(clientDir, "Leaderboard.tsx"), "utf8");
assert(
  schemaSrc.includes("interface JobTimingFields") &&
    schemaSrc.includes("job: OpsJobRow;") &&
    schemaSrc.includes("feedbackId?: string | null;") &&
    !schemaSrc.includes("interface UserDto") &&
    !schemaSrc.includes("interface LeaderboardUserTasksResponse") &&
    !schemaSrc.includes("projectSlug"),
  "schema.ts must reflect consolidated Batch 3A DTOs without legacy UserDto/LeaderboardUserTasksResponse/projectSlug",
);
assert(
  leaderboardSrc.includes("Slice<LeaderboardTaskItem>") && !leaderboardSrc.includes("LeaderboardUserTasksResponse"),
  "Leaderboard must use Slice<LeaderboardTaskItem> pagination",
);
assert(
  cardDossierSrc.includes("highlightSessionId") && !cardDossierSrc.includes("matchSessionsToFeedbacks"),
  "CardDossierDrawer must locate highlightJobId via highlightSessionId and drop matchSessionsToFeedbacks",
);
assert(
  !navSrc.includes('"files"') && adminPanelSrc.includes("ProjectDocsDrive"),
  "ProjectSubview must remove 'files' from Cosmos while preserving ProjectDocsDrive in AdminPanel",
);
assert(
  !formControlsSrc.includes("<select"),
  "FormControls.tsx must never use native browser <select>",
);
const popoverZ = Number(stylesCss.match(/\.vl-select-popover\s*\{[^}]*z-index:\s*(\d+)/)?.[1] || 0);
assert(popoverZ >= 300, `vl-select-popover must define z-index >= 300 to stay above modals (got ${popoverZ})`);
for (const overlayFile of ["Modal.tsx", "SlideOverDrawer.tsx", "CommandPalette.tsx", "FormControls.tsx"]) {
  const src = readFileSync(resolve(clientDir, overlayFile), "utf8");
  assert(src.includes("useBackdropDismiss"), `${overlayFile} must use useBackdropDismiss to prevent drag-out backdrop dismissal`);
}

// 15. Verify MILESTONE vertical slices anchor to main spiral arm around centerId (even pre-TERMINAL)
const msNodes: ProgressNode[] = [
  makeNode({ id: "GENESIS", cardKind: "GENESIS", status: "blocked" }),
  makeNode({ id: "S0", cardKind: "SPEC", status: "completed", parentCardCode: "GENESIS", splitDepth: 1 }),
  makeNode({ id: "M01", cardKind: "MILESTONE", status: "completed", parentCardCode: "GENESIS", splitDepth: 1 }),
  makeNode({ id: "M02", cardKind: "MILESTONE", status: "active", parentCardCode: "GENESIS", splitDepth: 1 }),
  makeNode({ id: "P01", cardKind: "PROOF", status: "completed", parentCardCode: "M01", splitDepth: 2 }),
  makeNode({ id: "MS01", cardKind: "SPEC", status: "completed", parentCardCode: "M01", splitDepth: 2 }),
];
const msBodies = buildGalaxyBodies(msNodes, [
  { source: "S0", target: "M01" },
  { source: "P01", target: "M01" },
  { source: "MS01", target: "M01" },
  { source: "M01", target: "GENESIS" },
  { source: "M02", target: "GENESIS" },
]);
const msById = new Map(msBodies.map((b) => [b.id, b]));
assert(msById.get("M01")?.tier === 1 && msById.get("M01")?.parentId === SYNTHETIC_TERMINAL_ID, "M01 must be Tier-1 main-arm star around centerId");
assert(msById.get("M02")?.tier === 1 && msById.get("M02")?.parentId === SYNTHETIC_TERMINAL_ID, "M02 must be Tier-1 main-arm star around centerId");
assert(msById.get("S0")?.parentId === "GENESIS", "direct GENESIS SPEC S0 must remain in GENESIS white-hole cluster");
assert(msById.get("P01")?.parentId === "M01" && msById.get("P01")?.tier === 2, "P01 must orbit MILESTONE M01");
assert(msById.get("MS01")?.parentId === "M01" && msById.get("MS01")?.tier === 2, "local SPEC MS01 must orbit MILESTONE M01");
assert(CARD_KIND_LABELS.MILESTONE === "里程碑", "CARD_KIND_LABELS must include MILESTONE");
assert(feedbackReasonTone("MILESTONE_ROLLED_BACK") === "danger", "MILESTONE_ROLLED_BACK must render danger tone");

// 16. Verify navigation helpers & AgentRunDrawer event merging / duration calculations
const agentDrawerSrc = readFileSync(resolve(clientDir, "mission/AgentRunDrawer.tsx"), "utf8");
assert(
  parseAccountTab("onboarding") === "onboarding" &&
    parseAccountTab("llm") === "llm" &&
    parseAccountTab("security") === "security" &&
    parseAccountTab("unknown") === "security" &&
    viewURL("account", { tab: "onboarding" }) === "/?view=account&tab=onboarding" &&
    parseInitialLocation("?view=account&tab=llm").view === "account" &&
    parseInitialLocation("?view=account&tab=llm").accountTab === "llm",
  "navigation helpers must parse and format 3-group settings view & tabs cleanly",
);
const mkEv = (seq: number): AgentRunEventDto => ({ seq, ts: 1000 + seq, type: "assistant", isError: false });
const mergedOutOfOrder = mergeEventsBySeq([mkEv(104), mkEv(105), mkEv(106)], [mkEv(100), mkEv(101), mkEv(104), mkEv(105)]);
assert(
  mergedOutOfOrder.map((e) => e.seq).join(",") === "100,101,104,105,106" &&
    agentDrawerSrc.includes("initializedRef.current") &&
    agentDrawerSrc.includes("Math.max(nextOffsetRef.current") &&
    agentDrawerSrc.includes("FAILED:") &&
    agentDrawerSrc.includes("INTERRUPTED:") &&
    agentDrawerSrc.includes("/resume") &&
    agentRunElapsedSec({ status: "STOPPED", elapsedMs: 125_000, startedAt: "2026-01-01T00:00:00Z", finishedAt: "2026-01-01T05:00:00Z", createdAt: "2026-01-01T00:00:00Z" }, 1_800_000_000) === 125 &&
    agentRunElapsedSec({ status: "RUNNING", elapsedMs: 120_000, startedAt: "2026-01-01T00:00:00Z", finishedAt: null, createdAt: "2026-01-01T00:00:00Z" }, Math.floor(Date.parse("2026-01-01T00:01:30Z") / 1000)) === 210 &&
    durationInputToMinutes("90", "m").minutes === 90 &&
    Boolean(durationInputToMinutes("1.5", "m").error) &&
    durationInputToMinutes("1.5", "h").minutes === 90 &&
    durationInputToMinutes("0.5", "d").minutes === 720 &&
    durationInputToMinutes("1", "d").minutes === 1440 &&
    durationInputToMinutes("", "h").minutes === null &&
    formatModelOptionLabel("hy4-flash", "Hy4.1 flash") === "hy4-flash · Hy4.1 flash" &&
    formatModelOptionLabel("glm-5.4", "GLM-5.4") === "glm-5.4" &&
    formatModelOptionLabel("anthropic/claude-opus-5.6", "Claude Opus 5.6") === "anthropic/claude-opus-5.6",
  "AgentRunDrawer must preserve monotonic seq ordering, mount-race guards, explicit FAILED/INTERRUPTED mapping, same-run /resume, and cumulative elapsedMs timer",
);

// 17. Verify inline math card titles & uniform path truncation
const inlineDelim = renderInlineMathHtml("Sobolev $W^{k,2}$ space");
const inlineBare = renderInlineMathHtml("Sobolev W^{k,2} and H^F• = f_! map for PR_HA_CECH_CONE");
const inlinePath = renderInlineMathHtml("src/Targets/Foo_Bar.lean");
const inlineXss = renderInlineMathHtml("<script>alert(1)</script> W^{k,2}");
assert(
  inlineDelim.includes("katex") &&
    inlineBare.includes("katex") &&
    inlineBare.includes("PR_HA_CECH_CONE") &&
    inlinePath === "src/Targets/Foo_Bar.lean" &&
    !inlineXss.includes("<script>") &&
    inlineXss.includes("&lt;script&gt;"),
  "renderInlineMathHtml must render delimited & bare inline math safely without touching snake_case/paths or allowing XSS",
);
const truncTarget = middleTruncatePath("src/Targets/ResolutionFundamentalData.lean", 28);
assert(
  truncTarget.startsWith("…/") && truncTarget.includes("Resolution") && truncTarget.endsWith(".lean"),
  `middleTruncatePath must preserve leading ellipsis + filename head/tail cleanly (got ${truncTarget})`,
);
const pandocRoadmapSample = [
  "- (B)：定向实 (n) 维流形，虚维数 (d=n-r)，且 (F_I) 紧致；",
  "- (S=s\\^{-1}(0))，允许 (S=`\\varnothing`{=tex})；",
  "\\[ `\\operatorname{LocalClass}`{=tex}*d(S) = `\\varprojlim`{=tex}*{S`\\subseteq `{=tex}W`\\subseteq `{=tex}B} H_d(W;`\\mathbb `{=tex}Q). \\]",
  "- (`\\lambda`{=tex}*`\\alpha`{=tex}:F*`\\alpha`{=tex}`\\to `{=tex}E\\|*{V*`\\alpha`{=tex}})",
  "\\[ X_I= `\\left`{=tex}{ (x,(e\\_`\\alpha`{=tex})*{`\\alpha`{=tex}`\\in `{=tex}I}) `\\middle`{=tex}\\|\\ x`\\in`{=tex}`\\bigcap`{=tex}*{`\\alpha`{=tex}`\\in `{=tex}I}V\\_`\\alpha`{=tex}, s_0\\<`\\cdots`{=tex} `\\right`{=tex}}. \\]",
  "\\[ `\\boxed{\n\\text{Every compact zero locus}\n\\Longrightarrow\n\\text{finite atlas}.\n}`{=tex} \\]",
].join("\n\n");
const pandocRoadmapRendered = renderMarkdownMath(pandocRoadmapSample);
assert(
  pandocRoadmapRendered.warnings.length === 0 &&
    !pandocRoadmapRendered.html.includes("katex-error") &&
    !pandocRoadmapRendered.html.includes("*d(S)") &&
    !pandocRoadmapRendered.html.includes("(B)") &&
    !pandocRoadmapRendered.html.includes("=tex") &&
    !pandocRoadmapRendered.html.includes("\\<span") &&
    pandocRoadmapRendered.html.includes("S=s^{-1}(0)") &&
    pandocRoadmapRendered.mathCount >= 10,
  `Pandoc roadmap sample must render cleanly with 0 warnings (got warnings=${JSON.stringify(pandocRoadmapRendered.warnings)}, mathCount=${pandocRoadmapRendered.mathCount})`,
);
const texTabularSample = `\\begin{center}
\\begin{tabular}{lll}
\\hline
内容 & 文件 & 来源\\\\
\\hline
\\texttt{pullSign\\_face} & \\texttt{Impl/Full/SA/PullFaces} & \\textbf{本卡}\\\\
\\hline
\\end{tabular}
\\end{center}`;
const texTabularRendered = renderTex(texTabularSample);
assert(
  texTabularRendered.warnings.length === 0 &&
    texTabularRendered.html.includes('<table class="tex-table">') &&
    texTabularRendered.html.includes("<thead>") &&
    texTabularRendered.html.includes("pullSign_face") &&
    !texTabularRendered.html.includes("tex-fallback"),
  `TeX tabular must render natively as HTML table with 0 warnings (got warnings=${JSON.stringify(texTabularRendered.warnings)})`,
);

// 18. Verify formatTokens and stats navigation helpers
assert(
  formatTokens(0) === "0" &&
    formatTokens(950) === "950" &&
    formatTokens(1500) === "1.5k" &&
    formatTokens(2_500_000) === "2.50M" &&
    formatTokens(1_250_000_000) === "1.25B" &&
    viewURL("stats") === "/?view=stats" &&
    parseInitialLocation("?view=stats").view === "stats",
  "formatTokens and stats navigation URL helpers must stay intact",
);

// 18b. patchJobProgressRow clears stale previous-step counts & updates/preserves activeStepStartedAt cleanly
const patchedProgress = patchJobProgressRow(
  {
    phase: "seeding",
    attempt: 1,
    activeStepLabel: "同步构建缓存",
    activeStepProgressCurrent: 169,
    activeStepProgressTotal: 169,
    activeStepProgressUnit: "modules",
    activeStepStartedAt: 1000,
  },
  { phase: "compiling", attempt: 1, activeStepLabel: "目标文件编译", activeStepStartedAt: 1042 },
);
const patchedSameStepNoTs = patchJobProgressRow(
  { phase: "compiling", attempt: 1, activeStepLabel: "目标文件编译", activeStepProgressCurrent: 1, activeStepProgressTotal: 4, activeStepStartedAt: 1042 },
  { phase: "compiling", attempt: 1, activeStepLabel: "目标文件编译", activeStepProgressCurrent: 2, activeStepProgressTotal: 4 },
);
const patchedStepClearedTs = patchJobProgressRow(
  { phase: "compiling", attempt: 1, activeStepLabel: "目标文件编译", activeStepStartedAt: 1042 },
  { phase: "axiom_audit", attempt: 1, activeStepLabel: "显式公理审计" },
);
assert(
  patchedProgress?.activeStepLabel === "目标文件编译" &&
    patchedProgress.activeStepProgressCurrent === null &&
    patchedProgress.activeStepProgressTotal === null &&
    patchedProgress.activeStepProgressUnit === null &&
    patchedProgress.activeStepStartedAt === 1042 &&
    patchedSameStepNoTs?.activeStepStartedAt === 1042 &&
    patchedStepClearedTs?.activeStepStartedAt === null,
  `patchJobProgressRow must clear stale progress counts on step transition and manage activeStepStartedAt: ${JSON.stringify({ patchedProgress, patchedSameStepNoTs, patchedStepClearedTs })}`,
);

// 18d. Lean 3D Phyllotaxis Proof Bloom (墨莲涌泉) DAG layout, cycle safety, high-scale budget & dual-realm palette
const bloomDagMods: import("../client/schema").LeanModule[] = [
  { id: "src.Demo.Specs.Base", path: "src/Demo/Specs/Base.lean", imports: ["Mathlib.Data.Nat.Basic"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 12, declarationIndex: [] },
  { id: "src.Demo.Impl.Sieve.A", path: "src/Demo/Impl/Sieve/A.lean", imports: ["Demo.Specs.Base"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 20, declarationIndex: [] },
  { id: "src.Demo.Impl.Sieve.B", path: "src/Demo/Impl/Sieve/B.lean", imports: ["Demo.Impl.Sieve.A", "Demo.Specs.Base"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 18, declarationIndex: [] },
  { id: "src.Targets.Main", path: "src/Targets/Main.lean", imports: ["Demo.Impl.Sieve.B"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 6, declarationIndex: [] },
  { id: "docs.Scratch", path: "docs/Scratch.lean", imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 3, declarationIndex: [] },
];
const bloomLayout = buildLeanBloomLayout(bloomDagMods);
assert(
  bloomLayout.maxDepth === 3 &&
    bloomLayout.nodes.every(nd => Number.isFinite(nd.x) && Number.isFinite(nd.y) && Number.isFinite(nd.z)),
  `bloom layout must compute true DAG depth 3 with finite coords, got maxDepth=${bloomLayout.maxDepth}`,
);
const baseIdx = bloomLayout.nodeIndexById.get("src.Demo.Specs.Base")!;
const sieveAIdx = bloomLayout.nodeIndexById.get("src.Demo.Impl.Sieve.A")!;
const sieveBIdx = bloomLayout.nodeIndexById.get("src.Demo.Impl.Sieve.B")!;
const mainIdx = bloomLayout.nodeIndexById.get("src.Targets.Main")!;
const scratchIdx = bloomLayout.nodeIndexById.get("docs.Scratch")!;
assert(
  bloomLayout.nodes[baseIdx]!.topoDepth === 0 &&
    bloomLayout.nodes[baseIdx]!.externalImportCount === 1 &&
    bloomLayout.nodes[sieveAIdx]!.topoDepth === 1 &&
    bloomLayout.nodes[sieveBIdx]!.topoDepth === 2 &&
    bloomLayout.nodes[mainIdx]!.topoDepth === 3 &&
    bloomLayout.nodes[scratchIdx]!.isolated === true,
  "bloom layout must track exact topoDepth, external imports, and isolated modules",
);
const coneA = computeDirectionalCone(bloomLayout.edges, sieveAIdx);
assert(
  coneA.upstreamNodes.has(baseIdx) &&
    coneA.downstreamNodes.has(sieveBIdx) &&
    coneA.downstreamNodes.has(mainIdx) &&
    !coneA.upstreamNodes.has(mainIdx),
  "computeDirectionalCone must separate upstream and downstream modules",
);
const coneAAdj = computeDirectionalCone(bloomLayout.edges, sieveAIdx, bloomLayout);
assert(
  bloomLayout.upstreamAdj.size > 0 &&
    bloomLayout.downstreamAdj.size > 0 &&
    coneAAdj.upstreamNodes.size === coneA.upstreamNodes.size &&
    coneAAdj.downstreamNodes.size === coneA.downstreamNodes.size &&
    coneAAdj.upstreamEdges.length === coneA.upstreamEdges.length &&
    coneAAdj.downstreamEdges.length === coneA.downstreamEdges.length &&
    [...coneA.upstreamNodes].every(id => coneAAdj.upstreamNodes.has(id)) &&
    [...coneA.downstreamNodes].every(id => coneAAdj.downstreamNodes.has(id)),
  "computeDirectionalCone with precomputed adjacency must match full-edge scan",
);
const cappedSame = appendCappedText("line1\n", "line2\n", 100);
assert(!cappedSame.truncated && cappedSame.text === "line1\nline2\n", "appendCappedText must keep text below cap");
const cappedTrim = appendCappedText("alpha\nbeta\ngamma\n", "delta\n", 14);
assert(
  cappedTrim.truncated && cappedTrim.text === "gamma\ndelta\n",
  `appendCappedText must trim oldest whole lines when exceeding cap, got ${JSON.stringify(cappedTrim.text)}`,
);
// Cycle safety check
const cyclicLayout = buildLeanBloomLayout([
  { id: "src.C.A", path: "src/C/A.lean", imports: ["C.B"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] },
  { id: "src.C.B", path: "src/C/B.lean", imports: ["C.A"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] },
]);
assert(
  cyclicLayout.nodes.length === 2 &&
    cyclicLayout.nodes.every(nd => Number.isFinite(nd.x) && Number.isFinite(nd.y) && Number.isFinite(nd.z) && Number.isFinite(nd.depthNorm)),
  "cyclic Lean modules must never produce NaN coordinates",
);
// High-scale 600-module backbone budget check
const denseMods: import("../client/schema").LeanModule[] = Array.from({ length: 600 }, (_, i) => ({
  id: `src.Big.Br${i % 6}.M${i}`,
  path: `src/Big/Br${i % 6}/M${i}.lean`,
  imports: i >= 6 ? [`Big.Br${i % 6}.M${i - 6}`, `Big.Br${(i + 1) % 6}.M${Math.floor(i / 2)}`] : [],
  declarations: [],
  taskIds: [],
  notePaths: [],
  blobHash: "",
  declarationCount: (i % 17) + 1,
  declarationIndex: [],
}));
const denseLayout = buildLeanBloomLayout(denseMods);
const denseBackbone = denseLayout.edges.filter(e => e.backbone).length;
assert(
  denseLayout.nodes.length === 600 &&
    denseLayout.sectors.length <= 10 &&
    denseBackbone > 0 &&
    denseBackbone <= 680 &&
    denseLayout.edges.every(e => Number.isFinite(e.fromDepthNorm) && Number.isFinite(e.toDepthNorm)) &&
    denseLayout.nodes.every(nd => Number.isFinite(nd.x) && Number.isFinite(nd.y) && Number.isFinite(nd.z)),
  `dense 600-module bloom layout must cap backbone <= 680 (got ${denseBackbone}) and sectors <= 10`,
);
// Two-sector apex closure check: few-sector graphs must not leave a giant angular slit near the top
const twoSectorMods: import("../client/schema").LeanModule[] = Array.from({ length: 160 }, (_, i) => {
  const isDocs = i >= 120;
  const depth = i % 8;
  const id = isDocs ? `docs.Doc${i}` : `src.Proj.Full.M${i}`;
  const path = isDocs ? `docs/Doc${i}.lean` : `src/Proj/Full/M${i}.lean`;
  const imports = depth > 0 ? [isDocs ? `docs.Doc${i - 1}` : `Proj.Full.M${i - 1}`] : [];
  return { id, path, imports, declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 5, declarationIndex: [] };
});
const twoSectorLayout = buildLeanBloomLayout(twoSectorMods);
const upperAngles = twoSectorLayout.nodes
  .filter(nd => !nd.isolated && nd.depthNorm >= 0.75)
  .map(nd => Math.atan2(nd.z, nd.x))
  .sort((a, b) => a - b);
let maxUpperGap = 0;
for (let i = 0; i < upperAngles.length; i++) {
  const next = i + 1 < upperAngles.length ? upperAngles[i + 1]! : upperAngles[0]! + Math.PI * 2;
  maxUpperGap = Math.max(maxUpperGap, next - upperAngles[i]!);
}
assert(
  twoSectorLayout.sectors.length === 2 && maxUpperGap < 0.45,
  `two-sector bloom layout must close smoothly near the apex without a wide slit (maxUpperGap=${maxUpperGap.toFixed(3)})`,
);
// Isolated-branch exclusion check: a Docs branch composed of isolated modules must not reserve an empty wedge
const isoDocsMods: import("../client/schema").LeanModule[] = Array.from({ length: 180 }, (_, i) => {
  const isDocs = i >= 100;
  const depth = i % 10;
  const id = isDocs ? `docs.Doc${i}` : `src.Proj.Full.M${i}`;
  const path = isDocs ? `docs/Doc${i}.lean` : `src/Proj/Full/M${i}.lean`;
  const imports = !isDocs && depth > 0 ? [`Proj.Full.M${i - 1}`] : [];
  return { id, path, imports, declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 5, declarationIndex: [] };
});
const isoDocsLayout = buildLeanBloomLayout(isoDocsMods);
const isoDomeAngles = isoDocsLayout.nodes
  .filter(nd => !nd.isolated)
  .map(nd => Math.atan2(nd.z, nd.x))
  .sort((a, b) => a - b);
let maxIsoDomeGap = 0;
for (let i = 0; i < isoDomeAngles.length; i++) {
  const next = i + 1 < isoDomeAngles.length ? isoDomeAngles[i + 1]! : isoDomeAngles[0]! + Math.PI * 2;
  maxIsoDomeGap = Math.max(maxIsoDomeGap, next - isoDomeAngles[i]!);
}
assert(
  isoDocsLayout.sectors.length === 1 && maxIsoDomeGap < 0.45,
  `isolated Docs branch must not carve an empty wedge into the dome (sectors=${isoDocsLayout.sectors.length}, maxGap=${maxIsoDomeGap.toFixed(3)})`,
);
// Dual-realm palette check
const lightDepthRoot = resolveLeanNodeRgb({ depthNorm: 0, hubScore: 0, layer: "specs" }, "depth", "light");
const darkDepthRoot = resolveLeanNodeRgb({ depthNorm: 0, hubScore: 0, layer: "specs" }, "depth", "dark");
assert(
  layerColor("impl", "light") === "#4A6B82" &&
    layerColor("impl", "dark") === "#7EA6C2" &&
    lightDepthRoot[0] !== darkDepthRoot[0],
  "Lean dual-realm mineral colors must differ cleanly by theme",
);

// 18b. Hypergraph Atlas (leanAtlasLayout + leanGraphGeometry) checks
{
  const emptyAtlas = computeLeanAtlasLayout([]);
  assert(emptyAtlas.nodes.length === 0 && Object.keys(emptyAtlas.nodePositions).length === 0, "empty atlas layout");

  const smallMods: import("../client/schema").LeanModule[] = [
    { id: "src.Demo.Specs.Alg.Defs", path: "src/Demo/Specs/Alg/Defs.lean", imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 10, declarationIndex: [] },
    { id: "src.Demo.Specs.Alg.Basic", path: "src/Demo/Specs/Alg/Basic.lean", imports: ["Demo.Specs.Alg.Defs"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 8, declarationIndex: [] },
    { id: "src.Demo.Impl.Alg.Core", path: "src/Demo/Impl/Alg/Core.lean", imports: ["Demo.Specs.Alg.Basic"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 16, declarationIndex: [] },
    { id: "src.Demo.Impl.Topo.Bridge", path: "src/Demo/Impl/Topo/Bridge.lean", imports: ["Demo.Specs.Alg.Defs", "Demo.Impl.Alg.Core"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 12, declarationIndex: [] },
    { id: "src.Targets.P01_Main", path: "src/Targets/P01_Main.lean", imports: ["Demo.Impl.Topo.Bridge"], declarations: [], taskIds: ["P01"], notePaths: [], blobHash: "", declarationCount: 4, declarationIndex: [] },
  ];
  const smallLayout = computeLeanAtlasLayout(smallMods);
  assert(smallLayout.nodes.length === 5 && smallLayout.edges.length === 5, "small atlas nodes & edges");
  for (const n of smallLayout.nodes) {
    const p = smallLayout.nodePositions[n.id];
    assert(p && Number.isFinite(p.x) && Number.isFinite(p.y), `non-finite atlas pos for ${n.id}`);
  }

  // Collapsed cut produces layer super-nodes & aggregated directional edges
  const collapsedCut = projectLeanAtlasCut(smallLayout.hierarchy, new Set([smallLayout.rootId]), smallLayout.edges, smallLayout.rootId);
  assert(
    collapsedCut.visibleAtomicIds.length === 0 &&
      collapsedCut.visibleSuperNodeIds.length === 3 &&
      collapsedCut.aggregatedEdges.length >= 2,
    `collapsed cut should yield 3 layer super-nodes & aggregated edges (got supers=${collapsedCut.visibleSuperNodeIds.length}, agg=${collapsedCut.aggregatedEdges.length})`,
  );

  // Expanded cut exposes all atomic modules & atomic edges
  const expandedSet = new Set(Object.keys(smallLayout.hierarchy));
  const expandedCut = projectLeanAtlasCut(smallLayout.hierarchy, expandedSet, smallLayout.edges, smallLayout.rootId);
  assert(
    expandedCut.visibleAtomicIds.length === 5 && expandedCut.visibleAtomicEdges.length === 5,
    "fully expanded cut should expose all 5 atomic nodes and 5 edges",
  );

  // Mixed atomic -> super-node cut keeps exact source layer attribution
  const mixedCut = projectLeanAtlasCut(
    smallLayout.hierarchy,
    new Set([smallLayout.rootId, "h:layer:specs"]),
    smallLayout.edges,
    smallLayout.rootId,
    smallLayout.nodeById,
  );
  const specsToImpl = mixedCut.aggregatedEdges.find(e => e.target === "h:layer:impl");
  assert(
    specsToImpl !== undefined && specsToImpl.dominantLayer === "specs",
    `mixed atomic->super edge from Specs must preserve dominantLayer='specs' (got ${specsToImpl?.dominantLayer})`,
  );

  // Single-module and cyclic import resilience
  const singleAtlas = computeLeanAtlasLayout([
    { id: "src.Solo.Specs.One", path: "src/Solo/Specs/One.lean", imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 3, declarationIndex: [] },
  ]);
  assert(singleAtlas.nodes.length === 1 && Number.isFinite(singleAtlas.nodePositions["src.Solo.Specs.One"]!.x), "single-module atlas layout");
  const cyclicAtlas = computeLeanAtlasLayout([
    { id: "src.Cyc.Impl.A", path: "src/Cyc/Impl/A.lean", imports: ["Cyc.Impl.B"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] },
    { id: "src.Cyc.Impl.B", path: "src/Cyc/Impl/B.lean", imports: ["Cyc.Impl.A"], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] },
  ]);
  assert(cyclicAtlas.nodes.length === 2 && cyclicAtlas.edges.length === 2 && cyclicAtlas.nodes.every(n => Number.isFinite(n.topoDepth)), "cyclic-import atlas layout");

  // Large 500-module hierarchy + layout speed & finiteness guard
  const t0 = performance.now();
  const largeMods: import("../client/schema").LeanModule[] = Array.from({ length: 500 }, (_, i) => {
    const isSpec = i < 60;
    const isTgt = i >= 450;
    const ns = `Ns${i % 16}`;
    const id = isSpec ? `src.Proj.Specs.${ns}.M${i}` : isTgt ? `src.Targets.G${i % 8}_T${i}` : `src.Proj.Impl.${ns}.M${i}`;
    const path = isSpec ? `src/Proj/Specs/${ns}/M${i}.lean` : isTgt ? `src/Targets/G${i % 8}_T${i}.lean` : `src/Proj/Impl/${ns}/M${i}.lean`;
    const imports: string[] = [];
    if (i > 0) imports.push(`Proj.${i - 1 < 60 ? "Specs" : "Impl"}.Ns${(i - 1) % 16}.M${i - 1}`);
    if (i >= 60) imports.push(`Proj.Specs.Ns${i % 16}.M${i % 60}`);
    return { id, path, imports, declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: (i % 20) + 1, declarationIndex: [] };
  });
  const largeHier = buildLeanHierarchy(largeMods);
  const implLayer = largeHier.hierarchy["h:layer:impl"]!;
  assert(implLayer.childNodeIds.length <= 14, `impl namespace count must be capped <= 14 (got ${implLayer.childNodeIds.length})`);
  const largeLayout = computeLeanAtlasLayout(largeMods);
  const elapsedMs = performance.now() - t0;
  assert(elapsedMs < 600, `500-module atlas layout took too long: ${elapsedMs.toFixed(1)}ms`);
  // Check sibling layer territories do not overlap
  const layerIds = largeLayout.hierarchy[largeLayout.rootId]!.childNodeIds;
  for (let i = 0; i < layerIds.length; i++) {
    for (let j = i + 1; j < layerIds.length; j++) {
      const a = largeLayout.hierarchyBounds[layerIds[i]!]!;
      const b = largeLayout.hierarchyBounds[layerIds[j]!]!;
      assert(Math.hypot(a.x - b.x, a.y - b.y) >= a.radius + b.radius - 1, `sibling layer overlap: ${layerIds[i]} vs ${layerIds[j]}`);
    }
  }

  // Geometry helpers: bundled curve, SpatialHashGrid, collision-free label placement
  const curve = computeBundledCurve(0, 0, 200, 0, { x: 20, y: 80 }, { x: 180, y: 80 }, 0.6, 1);
  assert(curve.cp1.y > 0 && curve.cp2.y > 0 && Number.isFinite(curve.mid.y), "bundled curve bends toward centroids");
  const grid = new SpatialHashGrid<{ x: number; y: number; r: number; id: string }>(40);
  grid.insert({ x: 100, y: 100, r: 10, id: "A" });
  grid.insert({ x: 300, y: 300, r: 10, id: "B" });
  assert(grid.queryPoint(104, 102)?.id === "A" && grid.queryPoint(500, 500) === null, "SpatialHashGrid hit test");
  const placed = placeLabelsCollisionFree([
    { id: "hi", text: "PrimaryHub", x: 100, y: 100, font: "600 12px sans-serif", fontSize: 12, color: "#fff", priority: 900 },
    { id: "lo", text: "Overlapped", x: 104, y: 102, font: "400 12px sans-serif", fontSize: 12, color: "#fff", priority: 100 },
    { id: "ok", text: "FarLabel", x: 300, y: 200, font: "400 12px sans-serif", fontSize: 12, color: "#fff", priority: 200 },
  ]);
  assert(placed.length === 2 && placed.some(l => l.id === "hi") && placed.some(l => l.id === "ok"), "collision-free labels keep higher priority");

  // 600-node flat-depth Targets cluster regression: must fill Vogel disk uniformly (no hollow left-rim crescent)
  const flatTargets: import("../client/schema").LeanModule[] = Array.from({ length: 596 }, (_, i) => ({
    id: `src.Targets.Item_${i}`,
    path: `src/Targets/Item_${i}.lean`,
    imports: i === 595 ? ["Targets.Item_0"] : [],
    declarations: [],
    taskIds: [],
    notePaths: [],
    blobHash: "",
    declarationCount: 4,
    declarationIndex: [],
  }));
  const flatLayout = computeLeanAtlasLayout(flatTargets);
  const tBound = flatLayout.hierarchyBounds["h:layer:targets"]!;
  let sumX = 0;
  let sumY = 0;
  const quads = [0, 0, 0, 0];
  for (const n of flatLayout.nodes) {
    const p = flatLayout.nodePositions[n.id]!;
    assert(Number.isFinite(p.x) && Number.isFinite(p.y), "flat target pos finite");
    sumX += p.x;
    sumY += p.y;
    const qi = (p.x >= tBound.x ? 1 : 0) + (p.y >= tBound.y ? 2 : 0);
    quads[qi] = (quads[qi] ?? 0) + 1;
  }
  const cx = sumX / flatLayout.nodes.length;
  const cy = sumY / flatLayout.nodes.length;
  const centroidOffset = Math.hypot(cx - tBound.x, cy - tBound.y);
  assert(
    centroidOffset < tBound.radius * 0.25 && quads.every(q => q > flatLayout.nodes.length * 0.15),
    `596-node flat Targets cluster must fill disk uniformly (centroidOffset=${centroidOffset.toFixed(1)}, r=${tBound.radius.toFixed(1)}, quads=${quads.join("/")})`,
  );

  // 8,000-module synthetic stress check: finite bounds & positive radii
  const hugeMods: import("../client/schema").LeanModule[] = Array.from({ length: 8000 }, (_, i) => {
    const bucket = i % 100;
    if (bucket < 6) return { id: `src.Big.Specs.S${i % 8}.M${i}`, path: `src/Big/Specs/S${i % 8}/M${i}.lean`, imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 5, declarationIndex: [] };
    if (bucket < 64) return { id: `src.Big.Impl.I${i % 16}.M${i}`, path: `src/Big/Impl/I${i % 16}/M${i}.lean`, imports: i > 6 ? [`Big.Specs.S${i % 8}.M${i - (i % 100)}`] : [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 6, declarationIndex: [] };
    if (bucket < 86) return { id: `src.Targets.T${i % 12}_X${i}`, path: `src/Targets/T${i % 12}_X${i}.lean`, imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 4, declarationIndex: [] };
    return { id: `docs.D${i % 6}.N${i}`, path: `docs/D${i % 6}/N${i}.lean`, imports: [], declarations: [], taskIds: [], notePaths: [], blobHash: "", declarationCount: 2, declarationIndex: [] };
  });
  const hugeLayout = computeLeanAtlasLayout(hugeMods);
  assert(
    hugeLayout.nodes.length === 8000 &&
      Number.isFinite(hugeLayout.bounds.minX) &&
      Number.isFinite(hugeLayout.bounds.maxX) &&
      hugeLayout.bounds.maxX > hugeLayout.bounds.minX &&
      hugeLayout.bounds.maxY > hugeLayout.bounds.minY,
    "8,000-module atlas layout must produce finite positive bounds",
  );
}

// 19. Cosmos SVG label sync policy & persistent pooled node reuse
{
  assert(COSMOS_SVG_INTERACT_TAIL_MS >= 120, "interaction tail must cover wheel/drag inertia");
  assert(
    shouldSyncCosmosLabels({ now: 100, lastSyncTs: 96, cameraActive: true, wasCameraActive: false, stateChanged: false, frozenJustRendered: false }),
    "active camera drag/flight must sync every frame without 48ms throttling",
  );
  assert(
    shouldSyncCosmosLabels({ now: 100, lastSyncTs: 96, cameraActive: false, wasCameraActive: true, stateChanged: false, frozenJustRendered: false }),
    "first idle frame after camera motion ends must flush final label positions",
  );
  assert(
    !shouldSyncCosmosLabels({ now: 120, lastSyncTs: 100, cameraActive: false, wasCameraActive: false, stateChanged: false, frozenJustRendered: false }),
    "idle steady state must remain throttled inside 48ms interval",
  );
  assert(
    shouldSyncCosmosLabels({ now: 148, lastSyncTs: 100, cameraActive: false, wasCameraActive: false, stateChanged: false, frozenJustRendered: false }),
    "idle steady state must refresh once 48ms interval elapses",
  );
  assert(
    shouldSyncCosmosLabels({ now: 110, lastSyncTs: 100, cameraActive: false, wasCameraActive: false, stateChanged: true, frozenJustRendered: false }),
    "hover/selection/preview state change must sync immediately",
  );
  assert(
    shouldSyncCosmosLabels({ now: 110, lastSyncTs: 100, cameraActive: false, wasCameraActive: false, stateChanged: false, frozenJustRendered: true }),
    "frozen render flush must sync immediately",
  );

  interface MockSvgEl extends SvgElementLike {
    tag: string;
    attrs: Map<string, string>;
    children: MockSvgEl[];
    attrWrites: number;
    textWrites: number;
  }
  const makeMockEl = (tag: string): MockSvgEl => {
    const el: MockSvgEl = {
      tag,
      attrs: new Map(),
      children: [],
      attrWrites: 0,
      textWrites: 0,
      _text: null as string | null,
      get textContent() { return (this as { _text: string | null })._text; },
      set textContent(val: string | null) {
        (this as { _text: string | null })._text = val;
        this.textWrites++;
      },
      setAttribute(name: string, value: string) {
        this.attrs.set(name, value);
        this.attrWrites++;
      },
      removeAttribute(name: string) {
        this.attrs.delete(name);
        this.attrWrites++;
      },
      appendChild(child: SvgElementLike) {
        this.children.push(child as MockSvgEl);
        return child;
      },
      removeChild(child: SvgElementLike) {
        const idx = this.children.indexOf(child as MockSvgEl);
        if (idx >= 0) this.children.splice(idx, 1);
        return child;
      },
      replaceChildren(...nodes: SvgElementLike[]) {
        this.children = nodes.map(n => n as MockSvgEl);
      },
    } as unknown as MockSvgEl;
    return el;
  };
  const countWrites = (root: MockSvgEl): { attrWrites: number; textWrites: number } => {
    let attrWrites = root.attrWrites;
    let textWrites = root.textWrites;
    for (const ch of root.children) {
      const sub = countWrites(ch);
      attrWrites += sub.attrWrites;
      textWrites += sub.textWrites;
    }
    return { attrWrites, textWrites };
  };

  const svgA = makeMockEl("svg");
  const layer = new CosmosLabelLayer(makeMockEl);
  const gDesktop: GalaxyLabelSpec = {
    id: "proj-1", opacity: "1.00", cx: "200.0", cy: "150.0", retR: "42.0",
    ringColor: "rgba(226,232,240,0.14)", ringWidth: "0.8", ringDash: "2.5 5",
    loadingHalo: null,
    callout: {
      mode: "desktop", points: "242.0,150.0 260.0,120.0 380.0,120.0", dotX: "242.0", dotY: "150.0",
      strokeCol: "rgba(250,250,250,0.34)", statusColor: "#7EA6C2", textAnchor: "start",
      textX: "266.0", titleY: "114.0", progY: "133.0",
      titleFill: "rgba(250,250,250,0.92)", titleFs: "13", titleWeight: "500",
      progFill: "rgba(212,212,216,0.70)", progFs: "11",
      titleText: "PNT+", progText: "100 / 200 · 50%",
    },
  };
  const bPill: BodyLabelSpec = {
    key: "proj-1:C01", hotRing: null, gx: "120.0", gy: "200.0", opacity: "0.90",
    width: "64.0", rectStroke: "rgba(255,255,255,0.22)", statusColor: "#4FA893",
    textFill: "rgba(250,250,250,0.92)", fontSize: "10.5", fontWeight: "500", labelText: "C01",
  };
  layer.sync(svgA, [gDesktop], [bPill]);
  const gGroup = svgA.children[0]!;
  const bGroup = svgA.children[1]!;
  const galaxyRoot1 = gGroup.children[0]!;
  const bodyPill1 = bGroup.children[1]!;
  const afterFirst = countWrites(svgA);

  // Move only coordinates — must reuse exact DOM nodes and avoid rewriting textContent
  layer.sync(
    svgA,
    [{ ...gDesktop, cx: "205.0", callout: { ...gDesktop.callout!, mode: "desktop", points: "247.0,150.0 265.0,120.0 385.0,120.0", dotX: "247.0", textX: "271.0" } }],
    [{ ...bPill, gx: "125.0" }],
  );
  const afterMove = countWrites(svgA);
  assert(gGroup.children[0] === galaxyRoot1 && bGroup.children[1] === bodyPill1, "SVG nodes must be reused across frames");
  assert(afterMove.textWrites === afterFirst.textWrites, "unchanged label textContent must not be rewritten during drag");

  // Switch galaxy callout to compact mode, then hide both entries
  layer.sync(
    svgA,
    [{
      ...gDesktop,
      callout: {
        mode: "compact", sx: "242.0", sy: "150.0", lx: "260.0", ly: "120.0",
        ux1: "260.0", ux2: "360.0", uy: "139.0", dotX: "265.0", dotY: "132.0",
        strokeCol: "rgba(250,250,250,0.34)", statusColor: "#7EA6C2",
        textX: "271.0", titleY: "135.0", progY: "150.0",
        titleFill: "rgba(250,250,250,0.92)", titleFs: "10", titleWeight: "500",
        progFill: "rgba(212,212,216,0.68)", progFs: "9",
        titleText: "PNT+", progText: "100 / 200 · 50%",
      },
    }],
    [],
  );
  const titleEl = galaxyRoot1.children[7]!;
  assert(titleEl.attrs.get("paint-order") === "stroke", "compact callout must apply paint-order stroke");
  assert(bodyPill1.attrs.get("display") === "none", "removed body pill must be hidden instead of destroyed");

  // Switch back to desktop mode: compact stroke attrs must be cleared
  layer.sync(svgA, [gDesktop], [bPill]);
  assert(!titleEl.attrs.has("paint-order") && bodyPill1.attrs.get("display") === undefined, "desktop switch must clear compact attrs and re-show reused pill");

  // Empty progText must hide the progress <text> node and restoring it must re-show the reused element
  const progEl = galaxyRoot1.children[8]!;
  layer.sync(svgA, [{ ...gDesktop, callout: { ...gDesktop.callout!, mode: "desktop", progText: "" } }], [bPill]);
  assert(progEl.attrs.get("display") === "none", "empty progText must hide galaxy progress text");
  layer.sync(svgA, [gDesktop], [bPill]);
  assert(galaxyRoot1.children[8] === progEl && progEl.attrs.get("display") === undefined && progEl.textContent === "100 / 200 · 50%", "non-empty progText must re-show reused progress text");

  // Re-attach cleanly when <svg> element remounts
  const svgB = makeMockEl("svg");
  layer.sync(svgB, [gDesktop], [bPill]);
  assert(layer.attachedSvg === svgB && svgB.children.length === 2, "CosmosLabelLayer must re-attach on remounted SVG");
  layer.dispose();
  assert(layer.attachedSvg === null && svgB.children.length === 0, "dispose must clear attached SVG children");
}

// 20. Leaderboard live diff helper (baseline skip, delta/rankUp, new entrant, unchanged omitted)
assert(Object.keys(diffLeaderboardMetrics([], [{ userId: 1, rank: 1, metric: 5 }])).length === 0, "empty prev baseline must not emit deltas");
const lbDiff = diffLeaderboardMetrics(
  [{ userId: 1, rank: 1, metric: 10 }, { userId: 2, rank: 2, metric: 9 }, { userId: 3, rank: 3, metric: 4 }],
  [{ userId: 2, rank: 1, metric: 11 }, { userId: 1, rank: 2, metric: 10 }, { userId: 3, rank: 3, metric: 4 }, { userId: 4, rank: 4, metric: 1 }],
);
assert(lbDiff[2]?.delta === 2 && lbDiff[2]?.rankUp === 1 && !lbDiff[2]?.isNew, "overtaking user must report delta and rankUp");
assert(lbDiff[4]?.isNew && lbDiff[4]?.delta === 1 && lbDiff[4]?.rankUp === 0, "new entrant must be flagged isNew");
assert(!lbDiff[1] && !lbDiff[3], "unchanged or dropped users without gain must be omitted");

// 21. Verify production dist/index.html points to the true #root-mounting JS entry-point
if (existsSync(distIndexPath)) {
  const m = /<script\b[^>]*type="module"[^>]*\bsrc="\/?([^"]+)"/i.exec(readFileSync(distIndexPath, "utf8"));
  const p = m?.[1] ? resolve(clientDir, "../dist", m[1]) : "";
  assert(Boolean(p && existsSync(p) && readFileSync(p, "utf8").includes('getElementById("root")')), "dist/index.html must mount React onto #root");
}

console.log("ALL FRONTEND RENDERING & HIGHLIGHTING CHECKS PASSED");
