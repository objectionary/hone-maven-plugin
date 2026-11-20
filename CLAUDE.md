# CLAUDE.md

Operational guidance for agents working on the `.phr` rewrite rules.
`README.md` explains *what* the pipeline does and how it is staged
(`1xx`–`7xx`), the shape of a `.phr` file, and the role of each phase — read
it first. This file covers only *where things live, how to add and debug a
rule, how to test, and what to avoid*.

## Where to look

<!-- markdownlint-disable MD013 -->
| Concern                              | File                                                                  |
| ------------------------------------ | --------------------------------------------------------------------- |
| Stream rules (one per file)          | `src/main/resources/org/eolang/hone/rules/streams/Nxx/NNN-name.phr`   |
| Demo / sanity rules                  | `src/main/resources/org/eolang/hone/rules/{none.yml,33-to-42.yml}`    |
| Pinned tool versions                 | `src/main/resources/org/eolang/hone/default-{phino,jeo}-version.txt`  |
| Pipeline orchestration               | `src/main/resources/org/eolang/hone/scaffolding/entry.sh`             |
| Phino invocation loop                | `src/main/resources/org/eolang/hone/scaffolding/rewrite.sh`           |
| Rule discovery and pattern selection | `src/main/java/org/eolang/hone/Rules.java`                            |
| Mojo with all user-facing knobs      | `src/main/java/org/eolang/hone/OptimizeMojo.java`                     |
| End-to-end test fixtures             | `src/test/resources/org/eolang/hone/optimize/streams/*.yml`           |
| Single-rule unit tests               | `src/test/phino/*.yml`                                                |
| Random pipeline generator            | `src/test/java/org/eolang/hone/RandomPipeline.java`                   |
| Grammar the generator walks          | `src/test/java/org/eolang/hone/Grammar.java`                          |
<!-- markdownlint-enable MD013 -->

## How to add a new rule

1. **Pick the stage.** Decide which of the seven phases (`1xx`–`7xx`,
   described in README) the rule belongs to — or that you are introducing a
   new phase between two — and pick the smallest unused `NNN-` prefix that
   places it correctly. Execution order is alphabetical by filename
   (`Collections.sort` in `Rules.discover()`), so the prefix *is* the
   schedule. Check `streams/` for the nearest neighbours before choosing.
   When the slot you need is between two *consecutive* numbers, reuse the lower
   one and let the name carry the ordering — the sort is over the whole
   filename, so `506-distill-filter-frame` < `506-distill-predicate-frame` <
   `507-distill-filter-frame-fallback` — and say so in the header comment.
2. **Write the `.phr` file** under
   `src/main/resources/org/eolang/hone/rules/streams/Nxx/` (the `Nxx/`
   subdirectory whose digit matches the rule's hundreds prefix). Start from
   the closest existing rule and keep its header block (`SPDX` +
   `# yamllint disable rule:line-length`).
   If the rule mints a synthetic name with `random-string`, embed its own
   `NNN` in the format pattern (`distill_501%d`, not `distill_%d`), so that no
   two rules can ever draw the same name; `RulesTest` enforces this.
3. **Run small-steps locally** on a representative `.phi` to see what your
   rule produces:

   ```bash
   mvn install -DskipTests
   mvn -Dhone.small-steps=true -Dhone.rules='streams/*' \
       org.eolang:hone-maven-plugin:1.0-SNAPSHOT:build \
       org.eolang:hone-maven-plugin:1.0-SNAPSHOT:optimize
   ```

   The version matters: with no version Maven resolves the plugin to the
   latest release on Central, whose own rules live inside its jar, so the rule
   just written under `src/main/resources/.../rules/` is never loaded.

   Inspect `target/hone/phi-optimized/...phi.NNN` files (the suffix width follows
   the rule count) to verify the delta.
4. **Add a single-rule unit test** under `src/test/phino/` (a `.yml` pack
   named after the rule) with a minimal input and the expected output.
5. **Add or update an end-to-end YAML** in
   `src/test/resources/org/eolang/hone/optimize/`. These specify the Java
   source to compile, the expected `log` lines, and the expected opcode
   counts (`before` = `javac` bytecode, `after` = optimized bytecode; a count
   of `0` asserts absence). Updating the `after` counts is normal when a rule
   changes how a pipeline is lowered.
6. **Bump the phino version** in `default-phino-version.txt` only if the rule
   depends on syntax or behaviour that ships in a newer phino.

## How to debug a rule

Run a single rule by hand without Maven:

```bash
phino rewrite --max-cycles 1 --max-depth 500 --preserve-order --sweet \
  --rule src/main/resources/org/eolang/hone/rules/streams/4xx/401-fuse.phr \
  /tmp/Foo.phi
```

The rewritten expression is printed on stdout. In small-steps mode
(`<smallSteps>true</smallSteps>` or `-Dhone.small-steps=true`) `rewrite.sh`
calls phino once per rule and saves `Foo.phi.001`, `Foo.phi.002`, … in
`target/hone/phi-optimized/`; `diff Foo.phi.007 Foo.phi.008` then shows exactly
what rule `nnn` did — the canonical way to bisect a misbehaving rule.

## How to extend beyond `streams/`

Two independent mechanisms:

- **Built-in subfolder.** Add a sibling directory next to `streams/` (for
  example `arithmetic/`), drop `.phr` files in with the same conventions, and
  select them with `<rules>arithmetic/*</rules>`. Anything under
  `org/eolang/hone/rules/` is discovered automatically via ClassGraph. The
  selection grammar supports wildcards and negation:
  `streams/4xx/*,!streams/4xx/411-*`.
- **External (extra) rules.** Without rebuilding the plugin, point `<extra>`
  at a directory of `.phr`/`.yml` files. `OptimizeMojo` copies them into a
  `hone-extra/` directory and `entry.sh` appends them *after* the built-in
  selection. Useful for project-local experiments.

## Running the test suite

`pom.xml` sets `<excludedGroups>deep</excludedGroups>` by default, which skips
the end-to-end optimize fixtures (`optimize/streams/*.yml`) and the
single-rule packs (`src/test/phino/*.yml`) — so `mvn test` alone exercises
only about half the suite and silently hides `.phr` regressions. Always run

```bash
mvn -Pdeep test
```

when verifying a rule change; the `deep` profile clears `excludedGroups` so
every `@Tag("deep")` test runs against the real `phino` binary on the host.

Every fixture under `optimize/streams/` is a pipeline somebody wrote on
purpose, which makes the suite evidence about the shapes we thought of and
nothing at all about the rest. `RandomPipelineOptimizationTest#preservesWhatRandomPipelinesPrint`
covers the rest: `RandomPipeline` walks the typed grammar of the Stream API that
`Grammar` holds — its productions, one per line, are where an operator or a
terminal joins the walk — and emits one pipeline per class, seeded by its index,
and the test compiles them, runs them, optimizes them, runs them again, and
compares what the two runs printed line by line. A seed is the whole
reproduction — `new RandomPipeline(7L)`
.java("random", "P0007")` prints the very class that failed, ready to paste into
a `.yml` fixture once the defect is understood. It walks 120 seeds by default;
`-Dhone.random.pipelines=240` moves that either way, and the count is the number
of `javac`-verified programs, not the number of Maven builds, so it costs little.

The walk picks more than operators. It picks the frame the pipeline sits in — a
`static` method or an instance one, a body that catches what the pipeline throws
or one that does not — and each frame opens productions the others cannot reach:
a lambda that reads `this`, which is the population `120` and `121` exist for
and that #689 found empty, and a `boom` operator that throws from inside the
walk and names the element it threw on, so the message is the oracle for how far
a fused body got before it unwound. Every frame passes four arguments — a
`long`, an `int`, a `double` and a `String` — that lambdas all over the grammar
capture, which is the only way to reach the capturing metafactory shapes
`112`–`126` lift. Two properties are decided last, once the walk knows where it
ended: a pipeline may go `parallel()`, which `222`–`225` refuse to fuse a `skip`
or a `distinct` through, and its terminal may return nothing at all. Whatever
you add to the grammar, keep the printed lines a function of the seed alone —
`parallel()` is offered only when nothing counts the traversal and no
floating-point reduction closes the pipeline, because a class that prints
differently on two sequential runs is not an oracle, it is a flake.

The walk steps around none of the shapes the rewrite is known to break: a
shape it reaches that breaks one earns its own fixture under `optimize/streams/`
once the defect is understood, instead of being skipped.

`RandomPipelineOptimizationTest#reachesEveryProductionOfTheGrammar` samples
2000 deterministic seeds and fails when a production in `Grammar` never
appears. This catches guards or filters in `RandomPipeline` that make a
production unreachable, so the walk may stay that wide.

## Tools to keep on hand

- **phino** — install on the host (`cabal install phino` matching the version
  pin in `default-phino-version.txt`) so the plugin skips Docker. `Phino`
  checks `phino --version` and runs directly if it matches; otherwise it falls
  back to Docker, which is slower.
- **jeo-maven-plugin** — the bytecode↔XMIR translator. When debugging a
  roundtrip failure, run `jeo:disassemble` and `jeo:assemble` by hand to
  bisect whether phino or jeo introduced the corruption.
- **GNU coreutils** — `entry.sh` and `rewrite.sh` need GNU `realpath` (or
  `grealpath`) and `parallel`. On macOS: `brew install coreutils parallel`.
- **`hone.debug=true`** — turns on both the phino debug log
  (`--log-level=debug`) and the `set -x` trace of the scripts. There is no
  `hone.verbose`: the `VERBOSE` the scripts read comes from
  `Logger.isDebugEnabled`, so Maven's own `-X` turns on the `verbose`
  messages alone.
- **`hone.grep-in`** — pre-filter regex on the XMIR text. The default is built
  from the fifteen stream operator names in `OptimizeMojo.DEFAULT_GREP_IN`, so
  a class calling any of them, `distinct` among the rest, is not skipped; set
  it to `.*` to disable.
- **`target/hone-statistics-<hone.classes>.csv` and `target/timings.csv`** —
  produced by `rewrite.sh` and `entry.sh`; useful for spotting rules that fire
  on many lines or files that take disproportionate time.

## What not to do

- Do not assume rules are independent. The `4xx` fuse pass relies on every
  operation having already been folded into `distill` by `3xx`; inserting an
  unfolded pragma at `350-` would silently break fusion on that method.
- Do not change `Collections.sort(names)` in `Rules.discover()`. The pipeline
  depends on alphabetical ordering as its scheduling mechanism.
- Do not let two rules share one `random-string` pattern. Phino guarantees
  minted names are unique only inside a single process, and it seeds its
  generator identically on every run since 0.0.106, so in small-steps mode —
  one process per rule — both rules draw the very same name and produce two
  methods with one name in one class. `711` then reverts an invokedynamic
  through the wrong wrapper and the class dies at link time with
  `LambdaConversionException` (see #777).
- Do not hand-edit `.class` files in `target/<hone.classes>-before-hone/`
  (`target/classes-before-hone/` by default). That directory is the backup the
  plugin makes before mutation; it is the only way to recover the
  pre-optimization bytecode without recompiling.
- Do not introduce a rule whose `result` contains constructs that
  `jeo:assemble` cannot translate back to bytecode. It is easy to invent
  𝜑-calculus that jeo cannot lower; verify roundtripping by running the
  end-to-end optimize goal, not just phino in isolation.
- Do not fuse the short-circuiting operations `limit()` and `takeWhile()`
  into a distill. A `mapMulti` body cannot cancel upstream traversal, so a
  counter or latch guard reproduces the values but not the traversal
  contract: it hangs on infinite sources (`Stream.iterate(...).limit(n)` in
  `sources.yml`) and fully traverses finite ones. They must stay as fusion
  barriers between independently fused runs; README explains the decision.
