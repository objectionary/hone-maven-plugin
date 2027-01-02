/*
 * SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
 * SPDX-License-Identifier: MIT
 */
package org.eolang.hone;

import com.jcabi.log.Logger;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.yegor256.Jaxec;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.cactoos.io.OutputTo;
import org.cactoos.io.ResourceOf;
import org.cactoos.io.TeeInput;
import org.cactoos.iterable.Mapped;
import org.cactoos.scalar.IoChecked;
import org.cactoos.scalar.LengthOf;
import org.cactoos.text.IoCheckedText;
import org.cactoos.text.TextOf;

/**
 * Converts Bytecode to Bytecode in order to make it faster.
 *
 * <p>This goal takes every {@code .class} file from the
 * {@code target/classes/} directory, converts it to {@code .xmir}
 * format (which is XML representation of <a href="https://www.eolang.org">EO</a>),
 * then converts {@code .xmir} to {@code .phi} (which is
 * <a href="https://arxiv.org/abs/2111.13384">𝜑-calculus</a>),
 * then optimizes it via
 * <a href="https://github.com/objectionary/phino">phino</a>,
 * and then back to {@code .xmir} and to {@code .class}. As a result,
 * you obtain optimized Bytecode in the {@code target/classes/} directory,
 * which supposedly works faster than before.</p>
 *
 * <p>The entire optimization pipeline happens inside Docker container,
 * which is run from the image specified in the {@code image} parameter.
 * The image may either be pulled or built locally. We recommend pulling
 * it from the Docker Hub with the help of the {@code pull} goal. Also,
 * we recommend deleting the image after optimization is done, with the help
 * of the {@code rmi} goal.</p>
 *
 * @since 0.1.0
 */
@Mojo(name = "optimize", defaultPhase = LifecyclePhase.PROCESS_CLASSES, requiresProject = false)
@SuppressWarnings({"PMD.TooManyFields", "PMD.GodClass"})
public final class OptimizeMojo extends AbstractMojo {

    /**
     * Default value for {@link #grepIn}.
     *
     * <p>This is a POSIX ERE pattern (the dialect understood by
     * {@code grep -E} in {@code rewrite.sh}) that selects every class whose
     * bytecode mentions at least one of the {@code java.util.stream} methods
     * that the {@code streams/} pipeline knows how to fuse. The pattern is
     * assembled by {@link Greppable} from the method names below; each name is
     * turned into its hex-byte form (for example {@code "map"} becomes
     * {@code 6D-61-70}, exactly the way jeo encodes a string literal inside a
     * {@code .xmir} file) and the alternatives are anchored between the closing
     * {@code >} of an opening tag and the opening {@code <} of a closing
     * tag.</p>
     *
     * <p>Anchoring between those XML tag boundaries means an alternative
     * matches only when the hex bytes are the <em>entire</em> content of an
     * {@code <o>} element, not when they happen to be a prefix or suffix of a
     * longer sequence (e.g. {@code "mapped/X"} or {@code "filtered"}, see
     * issue #449). Because of this each method needs its own alternative:
     * {@code "map"} does not cover {@code "mapMulti"} or {@code "mapToInt"},
     * so a class that uses only one of those would otherwise be skipped
     * entirely (see issues #678 and #705). Anchoring also keeps the pattern
     * free of PCRE lookaround, which {@code grep -E} cannot parse — a mismatch
     * that previously made {@code grep} reject every class and skip
     * optimization (see #671).</p>
     *
     * @since 0.19.0
     */
    static final String DEFAULT_GREP_IN = new Greppable(
        "filter",
        "map",
        "mapToInt",
        "mapToLong",
        "mapToDouble",
        "boxed",
        "peek",
        "distinct",
        "skip",
        "dropWhile",
        "flatMap",
        "flatMapToInt",
        "flatMapToLong",
        "flatMapToDouble",
        "mapMulti"
    ).toString();

    /**
     * Splitter for comma-separated values (with optional whitespace).
     */
    private static final Pattern COMMA = Pattern.compile("\\s*,\\s*");

    /**
     * Location of {@code .class} files to optimize inside
     * the {@code target} directory.
     *
     * @since 0.8.0
     */
    @Parameter(property = "hone.classes", defaultValue = "classes")
    private String classes;

    /**
     * List of built-in rules to use for optimization.
     *
     * <p>For example, {@code "simple,b*,!abc"} would include
     * the {@code simple} rule, all rules that start
     * with the {@code b} character, and exclude the {@code abc}
     * rule.</p>
     *
     * <p>In order to disable them all, simply set this parameter
     * to {@code none}.</p>
     *
     * <p>If you enable them all with {@code "*"}, your code most definitely
     * will be corrupted, because some rules are for testing purposes
     * only.</p>
     *
     * @since 0.1.0
     */
    @Parameter(property = "hone.rules", defaultValue = "none")
    private String rules;

    /**
     * List of extra rules to use for optimization, provided as
     * YAML files.
     *
     * <p>An entry may be a file or a directory. A directory is walked
     * recursively, so rules may be nested the way the built-in set is.</p>
     *
     * @since 0.1.0
     */
    @Parameter(property = "hone.extra")
    private List<String> extra;

    /**
     * Grep XMIR files to rewrite.
     *
     * <p>Using this regular expression, you can filter in (include) XMIR files that
     * need to be rewritten. It's advised to use this regex to
     * save time. This is a good example to filter in only the files
     * that contain {@code filter()} and {@code map()} methods:</p>
     *
     * <pre>&gt;(66-69-6C-74-65-72|6D-61-70)&lt;</pre>
     *
     * <p>Here, {@code 66-69-6C-74-65-72} stands for the {@code "filter"}
     * and {@code 6D-61-70} for the {@code "map"}, in hexadecimal format.</p>
     *
     * <p>To rewrite all files, use the {@code .*} pattern</p>
     *
     * @since 0.10.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.grep-in")
    @SuppressWarnings("PMD.ImmutableField")
    private String grepIn;

    /**
     * Names of the methods to grep XMIR files for.
     *
     * <p>A readable alternative to {@link #grepIn}: instead of writing
     * the hex-byte regular expression by hand, list the names of the methods
     * and the plugin builds the pattern from them, the same way it builds
     * the default one. This is the same filter as the example above:</p>
     *
     * <pre>-Dhone.grep-methods=filter,map</pre>
     *
     * <p>It can't be used together with a custom {@code grep-in}.</p>
     *
     * @since 0.33.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.grep-methods")
    private List<String> grepMethods;

    /**
     * Skip phino entirely.
     *
     * <p>If this is set to {@code true}, phino is not
     * executed and no rewriting happens.</p>
     *
     * @since 0.15.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.skip-phino", defaultValue = "false")
    private boolean skipPhino;

    /**
     * Skip if no .class files found.
     *
     * @since 0.16.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.skip-if-no-classes", defaultValue = "true")
    private boolean skipIfNoClasses;

    /**
     * Skip quietly if nothing is suitable for rewrite.
     *
     * <p>Some {@code .class} files may all get excluded from the pipeline
     * (for example, the {@code streams/} rules require Java 16 bytecode and
     * exclude every class below it), leaving nothing for the rewrite to work
     * on. If this is set to {@code true}, that situation is only logged and
     * the build proceeds; if {@code false}, the build fails.</p>
     *
     * @since 0.74.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.skip-if-not-suitable", defaultValue = "true")
    private boolean skipIfNotSuitable;

    /**
     * Skip the verification of the assembled bytecode.
     *
     * <p>After the rewriting, jeo assembles {@code .class} files back from
     * XMIR and verifies that each of them conforms to the JVM specification
     * and can be loaded. If this is set to {@code true}, that check is not
     * performed: the build is faster, but a broken class reaches the runtime
     * of the user and fails there with a {@code VerifyError}.</p>
     *
     * <p>Turn it on when the verifier stops on a type it can not resolve:
     * jeo knows only the classes it assembles, so a method that touches a
     * type from a dependency fails with {@code ClassNotFoundException}
     * instead of a verdict on the bytecode (see jeo#1763).</p>
     *
     * @since 0.31.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.skip-verification", defaultValue = "false")
    private boolean skipVerification;

    /**
     * Print all commands of all Bash scripts.
     *
     * <p>If this is set to {@code true}, all our internal bash scripts will
     * start with {@code set -x}. This will lead to very verbose
     * output but may help debug internal issues.</p>
     *
     * @since 0.11.0
     */
    @Parameter(property = "hone.debug", defaultValue = "false")
    private boolean debug;

    /**
     * Small steps or big steps?
     *
     * <p>Small steps mode will apply one rule at a time, producing separate
     * {@code .phi} files. This may be useful for debugging the rules. To the contrary,
     * big steps mode will apply all rules at once, which is faster but less
     * transparent for debugging.</p>
     *
     * @since 0.3.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.small-steps", defaultValue = "false")
    private boolean smallSteps;

    /**
     * How many rewriting cycles per rule to tolerate at maximum?
     *
     * <p>This number doesn't need to be changed. However, it may be used for debugging.
     * The larger the number, the longer optimization might take. We pass
     * this number to {@code phino} as the {@code --max-depth} argument.</p>
     *
     * @since 0.4.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.max-depth", defaultValue = "500")
    private int maxDepth;

    /**
     * How many rewriting cycles across all rules to tolerate at maximum?
     *
     * <p>This number doesn't need to be changed. However, it may be used for debugging.
     * The larger the number, the longer optimization might take. We pass
     * this number to {@code phino} as the {@code --max-cycles} argument.</p>
     *
     * <p>The default of one means phino walks the rule list once, in order,
     * and stops, so a rule is never offered the output of a rule that comes
     * after it. Phino's own default is 25, which keeps walking until nothing
     * changes; raising this value therefore lets the set run toward a
     * fixpoint, at the price of a longer build (see #1111).</p>
     *
     * @since 0.4.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.max-cycles", defaultValue = "1")
    private int maxCycles;

    /**
     * How many seconds to spend on each {@code .phi} file at most?
     *
     * <p>If rewriting for a file takes longer than the timeout,
     * the file remains untouched. The timeout doesn't lead to runtime
     * failure but only to the file processing being skipped.</p>
     *
     * <p>The minimum is 5 seconds, because {@code rewrite.sh} rejects
     * anything lower.</p>
     *
     * @since 0.11.0
     */
    @Parameter(property = "hone.timeout", defaultValue = "999")
    private int timeout;

    /**
     * How many seconds to wait after the TERM signal before force-killing a
     * timed-out phino process tree.
     *
     * <p>The watchdog of {@code rewrite.sh} sends TERM to the whole process
     * group once the {@code hone.timeout} deadline passes, then gives the tree
     * this grace window to clean up, and finally force-kills whatever survived,
     * so no orphan phino is left burning CPU (see #863).</p>
     *
     * @since 0.38.0
     */
    @Parameter(property = "hone.kill-grace", defaultValue = "10")
    private int killgrace;

    /**
     * How many threads to use for rewriting?
     *
     * <p>By default, it is set to zero, which means the number of threads
     * will be set to the number of CPUs on the machine. This is normally
     * the most efficient choice for large projects. Set it to {@code 1}
     * to disable parallelism, or to any positive value to cap the number
     * of worker threads.</p>
     *
     * @since 0.11.0
     */
    @Parameter(property = "hone.threads", defaultValue = "0")
    private int threads;

    /**
     * The list of all file extensions for the extra rules.
     *
     * @since 0.5.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.extra-extensions", defaultValue = "yml,yaml,phr")
    private String extraExtensions;

    /**
     * Include patterns for .class files.
     *
     * <p>An array of patterns to include specific {@code .class} files for optimization.
     * If not specified, all {@code .class} files will be included.</p>
     *
     * <p>Patterns are relative to the configured classes directory.</p>
     *
     * @since 0.1.0
     */
    @Parameter(property = "hone.includes")
    private String[] includes;

    /**
     * Exclude patterns for .class files.
     *
     * <p>An array of patterns to exclude specific {@code .class} files from optimization.
     * If not specified, no {@code .class} files will be excluded.</p>
     *
     * <p>Patterns are relative to the configured classes directory.</p>
     *
     * @since 0.1.0
     */
    @Parameter(property = "hone.excludes")
    private String[] excludes;

    /**
     * JEO version to use.
     *
     * @since 0.1.0
     * @checkstyle MemberNameCheck (6 lines)
     */
    @Parameter(property = "hone.jeo-version")
    private String jeoVersion;

    /**
     * EO cache directory.
     *
     * @since 0.1.0
     */
    @Parameter(property = "hone.cache", defaultValue = "${user.home}/.eo")
    private File cache;

    /**
     * Ctor.
     */
    public OptimizeMojo() {
        this.grepIn = OptimizeMojo.DEFAULT_GREP_IN;
    }

    @Override
    public void exec() throws IOException {
        OptimizeMojo.requireAtLeast("hone.timeout", this.timeout, 5);
        OptimizeMojo.requireAtLeast("hone.max-depth", this.maxDepth, 1);
        OptimizeMojo.requireAtLeast("hone.max-cycles", this.maxCycles, 1);
        OptimizeMojo.requireAtLeast("hone.kill-grace", this.killgrace, 0);
        OptimizeMojo.requireAtLeast("hone.threads", this.threads, 0);
        OptimizeMojo.grepPattern(this.grepIn, this.grepMethods);
        final Path legacy = this.legacy();
        if (Files.deleteIfExists(legacy)) {
            Logger.debug(this, "Statistics of the old name deleted: %[file]s", legacy);
        }
        if (this.withoutClasses() && this.skipIfNoClasses) {
            Files.deleteIfExists(this.stats());
            Logger.info(this, "The directory with classes is absent or empty, skipping");
            return;
        }
        if (this.target.mkdirs()) {
            Logger.info(this, "Target directory %[file]s created", this.target);
        } else {
            Logger.info(this, "Target directory %[file]s already exists", this.target);
        }
        if (this.cache.mkdirs()) {
            Logger.info(this, "Cache directory %[file]s created", this.cache);
        }
        this.optimize();
    }

    @Override
    void dropStaleStatistics() throws MojoExecutionException {
        try {
            Files.deleteIfExists(this.legacy());
            Files.deleteIfExists(this.stats());
        } catch (final IOException ex) {
            throw new MojoExecutionException(ex);
        }
    }

    /**
     * Return the user and group IDs of the current user, using the given C library.
     *
     * @param lib The C library to query for the IDs
     * @return A string in the format "uid:gid"
     */
    static String whoami(final OptimizeMojo.CLibrary lib) {
        return String.format(
            "%d:%d",
            lib.getuid(),
            lib.getgid()
        );
    }

    /**
     * Build a bind mount for the {@code --mount} option of Docker.
     *
     * <p>The long syntax is used, because the short {@code host:container}
     * one of {@code --volume} misparses a colon in the host path, which is
     * legal on Linux and is a part of every Windows drive (see #868, #1193).
     * The source is written as a whole quoted CSV field, because Docker CLI
     * parses the {@code --mount} value as CSV and an unquoted comma in the
     * path would split the option value (see #1346); inner quotes are doubled
     * per CSV escaping.</p>
     *
     * @param host The host path
     * @param container The container path
     * @return The bind-mount string
     */
    static String mount(final File host, final String container) {
        return String.format(
            "type=bind,\"source=%s\",target=%s",
            host.getAbsolutePath().replace("\"", "\"\""), container
        );
    }

    /**
     * Rewrite the {@code /target} (or {@code \target}) prefixes to the real
     * local path, tolerating backslash separators.
     *
     * @param target The local target directory
     * @param paths The includes/excludes patterns
     * @return The joined, rewritten patterns
     */
    static String localPaths(final String target, final String... paths) {
        return String.join(
            ",",
            new Mapped<>(
                p -> p.replaceAll(
                    "^[/\\\\]target(?=[/\\\\]|$)",
                    Matcher.quoteReplacement(target)
                ),
                paths
            )
        );
    }

    /**
     * The grep-in pattern to give to the scripts.
     *
     * <p>Without method names, it is the configured {@code grep-in}. With them,
     * it is the pattern {@link Greppable} builds from these names, unless
     * {@code grep-in} was changed too, since then it is not clear which of the
     * two filters the user wants.</p>
     *
     * @param pattern The configured {@code grep-in} pattern
     * @param methods The configured method names, or NULL if there are none
     * @return The pattern for {@code grep -E}
     */
    static String grepPattern(final String pattern, final List<String> methods) {
        final List<String> names = new ArrayList<>(0);
        if (methods != null) {
            for (final String method : methods) {
                final String name = method.trim();
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
        }
        final String result;
        if (names.isEmpty()) {
            result = pattern;
        } else if (OptimizeMojo.DEFAULT_GREP_IN.equals(pattern)) {
            result = new Greppable(names.toArray(new String[0])).toString();
        } else {
            throw new IllegalStateException(
                "The 'hone.grep-in' and 'hone.grep-methods' parameters can't be set together"
            );
        }
        return result;
    }

    private static void requireAtLeast(final String name, final int value, final int min) {
        if (value < min) {
            throw new IllegalStateException(
                String.format(
                    "The '%s' parameter must be %d or greater, but it is %d",
                    name, min, value
                )
            );
        }
    }

    private boolean withoutClasses() {
        final Path dir = this.target.toPath().resolve(this.classes);
        final boolean exists = dir.toFile().exists();
        final boolean without;
        if (exists) {
            try {
                without = !new Classes().in(dir);
            } catch (final IOException exception) {
                throw new IllegalStateException(
                    String.format(
                        "Failed to walk through classes directory '%s'",
                        dir
                    ),
                    exception
                );
            }
        } else {
            without = true;
        }
        return without;
    }

    // The name carries CLASSES, so executions for different directories keep
    // their own rows (see #1344). A nested directory is flattened into one
    // file name, because hone:summary scans the target directory only one
    // level deep:
    private Path stats() {
        return AbstractMojo.targetOrDefault(this.target).toPath().resolve(
            String.format(
                "hone-statistics-%s.csv",
                this.classes.replace('/', '-').replace('\\', '-')
            )
        );
    }

    // Statistics written before #1344 renamed them after hone.classes:
    private Path legacy() {
        return AbstractMojo.targetOrDefault(this.target).toPath()
            .resolve("hone-statistics.csv");
    }

    private void optimize() throws IOException {
        final long start = System.currentTimeMillis();
        final Path stats = this.stats();
        if (Files.deleteIfExists(stats)) {
            Logger.debug(this, "Statistics of the previous run deleted: %[file]s", stats);
        }
        this.timings.through(
            "optimize",
            () -> {
                if (this.alwaysWithDocker || !new Phino().available(this.phino())) {
                    this.withDocker();
                } else {
                    this.withoutDocker();
                }
            }
        );
        Logger.info(
            this,
            "Bytecode was optimized in '%s' in %[ms]s",
            this.target,
            System.currentTimeMillis() - start
        );
        if (stats.toFile().exists()) {
            final CSV csv = new CSV(stats);
            Logger.info(
                this,
                "Optimized %d/%d files",
                csv.count("Changed", CSV::positive),
                csv.size()
            );
        }
    }

    private void withDocker() throws IOException {
        final Path link = this.target.toPath().resolve(this.classes);
        if (Files.isSymbolicLink(link)
            && !link.toRealPath().startsWith(this.target.toPath().toRealPath())) {
            throw new IllegalStateException(
                String.format(
                    "The '%s' directory is a link to '%s', outside of '%s', and the Docker container sees only that directory; install phino locally, or keep the classes inside '%3$s'",
                    link, link.toRealPath(), this.target
                )
            );
        }
        new Docker(this.sudo).exec(this.dockerCommand());
    }

    private Collection<String> dockerCommand() throws IOException {
        final String tdir = "/target";
        final String cdir = "/eo-cache";
        final Collection<String> command = new ArrayList<>(
            Arrays.asList(
                "run",
                "--rm",
                "--init",
                "--mount", OptimizeMojo.mount(this.target, tdir),
                "--mount", OptimizeMojo.mount(this.cache, cdir),
                "--env", String.format("TARGET=%s", tdir),
                "--env",
                String.format("HOST_TARGET=%s", this.target.getAbsolutePath()),
                "--env", String.format("EO_CACHE=%s", cdir),
                "--env", "WORKDIR=/hone"
            )
        );
        final Path extdir = this.target.toPath().resolve("hone-extra");
        if (extdir.toFile().mkdirs()) {
            Logger.info(this, "Directory %[file]s created", extdir);
        }
        if (this.extra != null) {
            this.copyExtras(extdir);
            command.addAll(
                Arrays.asList(
                    "--env", String.format("EXTRA=%s/hone-extra", tdir)
                )
            );
        }
        command.addAll(
            Arrays.asList(
                "--env", String.format("JEO_VERSION=%s", this.jeo())
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("PHINO_VERSION=%s", this.phino())
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("HONE_VERSION=%s", this.hone())
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("CLASSES=%s", this.classes)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("SMALL_STEPS=%s", this.smallSteps)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("SKIP_PHINO=%s", this.skipPhino)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("SKIP_IF_NO_CLASSES=%s", this.skipIfNoClasses)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("SKIP_IF_NOT_SUITABLE=%s", this.skipIfNotSuitable),
                "--env", String.format("SKIP_VERIFICATION=%s", this.skipVerification)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("VERBOSE=%s", Logger.isDebugEnabled(this))
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("DEBUG=%s", this.debug)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env",
                String.format(
                    "GREP_IN=%s", OptimizeMojo.grepPattern(this.grepIn, this.grepMethods)
                )
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("MAX_DEPTH=%d", this.maxDepth)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("MAX_CYCLES=%d", this.maxCycles)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("THREADS=%d", this.threads)
            )
        );
        command.addAll(
            Arrays.asList(
                "--env", String.format("TIMEOUT=%d", this.timeout),
                "--env", String.format("KILL_GRACE=%d", this.killgrace)
            )
        );
        if (this.includes != null && this.includes.length > 0) {
            command.addAll(
                Arrays.asList(
                    "--env", String.format("INCLUDES=%s", String.join(",", this.includes))
                )
            );
        }
        if (this.excludes != null && this.excludes.length > 0) {
            command.addAll(
                Arrays.asList(
                    "--env", String.format("EXCLUDES=%s", String.join(",", this.excludes))
                )
            );
        }
        command.addAll(Arrays.asList("--env", "HONE_STATISTICS=true"));
        command.add("--user");
        command.add(OptimizeMojo.whoami());
        command.addAll(
            Arrays.asList(
                "--env",
                String.format(
                    "RULES=%s",
                    this.rulesAsString()
                )
            )
        );
        command.add(this.image);
        return command;
    }

    private void saveExtra(final Path src, final Path target) throws IOException {
        final long count;
        try (Stream<Path> stream = Files.list(target)) {
            count = stream.count();
        }
        final String name = String.format(
            "%04d-%s.yml",
            count,
            src.getFileName().toString().replaceAll("\\.[a-zA-Z0-9]+$", "")
        );
        final Path copy = target.resolve(name);
        if (copy.toFile().exists()) {
            throw new IllegalStateException(
                String.format(
                    "Extra rule %s already exists, something is wrong with our algorithm?",
                    copy
                )
            );
        }
        Files.copy(src, copy);
        Logger.info(
            this,
            "Extra rule '%s' copied to %[file]s from %[file]s",
            name, target, src
        );
    }

    private void copyExtras(final Path extdir) throws IOException {
        if (this.extra != null) {
            if (extdir.toFile().mkdirs()) {
                Logger.info(this, "Directory %[file]s created", extdir);
            }
            try (Stream<Path> stale = Files.list(extdir)) {
                stale.map(Path::toFile).forEach(File::delete);
            }
            for (final String ext : this.extra) {
                final Path src = this.basedir.toPath().resolve(ext);
                if (src.toFile().isDirectory()) {
                    Logger.info(
                        this,
                        "Scanning %[file]s for extra rules (%s)...",
                        src, this.extraExtensions
                    );
                    final String[] exts = OptimizeMojo.COMMA.split(this.extraExtensions);
                    try (Stream<Path> files = Files.walk(src.toRealPath())) {
                        final List<Path> yamls = files.filter(Files::isRegularFile).filter(
                            f -> Arrays.stream(exts).anyMatch(
                                extn -> f.getFileName().toString().endsWith(
                                    String.format(".%s", extn.trim())
                                )
                            )
                        ).sorted().collect(Collectors.toList());
                        for (final Path yaml : yamls) {
                            this.saveExtra(yaml, extdir);
                        }
                    }
                } else {
                    this.saveExtra(src, extdir);
                }
            }
        }
    }

    private static String whoami() {
        return OptimizeMojo.whoami(OptimizeMojo.CLibrary.INSTANCE);
    }

    private String rulesAsString() {
        return String.join(
            System.lineSeparator(),
            new Mapped<>(
                p -> String.format("rules/%s", p),
                new Rules(this.rules).yamls()
            )
        );
    }

    // @checkstyle NPathComplexityCheck (200 lines)
    @SuppressWarnings("PMD.NPathComplexity")
    private void withoutDocker() throws IOException {
        try (Mktemp temp = new Mktemp()) {
            final String[] files = {
                "entry.sh",
                "rewrite.sh",
            };
            for (final String file : files) {
                new IoChecked<>(
                    new LengthOf(
                        new TeeInput(
                            new ResourceOf(String.format("org/eolang/hone/scaffolding/%s", file)),
                            new OutputTo(temp.path().resolve(file))
                        )
                    )
                ).value();
            }
            for (final String file : new String[] {"entry.sh", "rewrite.sh"}) {
                temp.path().resolve(file).toFile().setExecutable(true);
            }
            new Rules("*").copyTo(temp.path().resolve("rules"));
            Jaxec jaxec = this.session(
                new Jaxec("bash", temp.path().resolve("entry.sh").toString())
                    .withEnv("TARGET", this.target.getAbsolutePath())
                    .withEnv("HOST_TARGET", "")
                    .withEnv("PHINO_VERSION", this.phino())
                    .withEnv("HONE_VERSION", this.hone())
                    .withEnv("HONE_STATISTICS", "true")
                    .withEnv("DEBUG", Boolean.toString(this.debug))
                    .withEnv("VERBOSE", Boolean.toString(Logger.isDebugEnabled(this)))
                    .withEnv("CLASSES", this.classes)
                    .withEnv("SMALL_STEPS", Boolean.toString(this.smallSteps))
                    .withEnv("SKIP_PHINO", Boolean.toString(this.skipPhino))
                    .withEnv("SKIP_IF_NOT_SUITABLE", Boolean.toString(this.skipIfNotSuitable))
                    .withEnv("SKIP_VERIFICATION", Boolean.toString(this.skipVerification))
                    .withEnv("GREP_IN", OptimizeMojo.grepPattern(this.grepIn, this.grepMethods))
                    .withEnv("MAX_DEPTH", Integer.toString(this.maxDepth))
                    .withEnv("MAX_CYCLES", Integer.toString(this.maxCycles))
                    .withEnv("THREADS", Integer.toString(this.threads))
                    .withEnv("TIMEOUT", Integer.toString(this.timeout))
                    .withEnv("KILL_GRACE", Integer.toString(this.killgrace))
                    .withEnv("RULES", this.rulesAsString())
                    // @checkstyle MethodBodyCommentsCheck (1 line)
                    // an inherited JDWP agent would bind the debug port twice (#1350)
                    .withEnv("MAVEN_OPTS", "")
                    .withEnv("MAVEN_DEBUG_OPTS", "")
            );
            if (this.extra != null && !this.extra.isEmpty()) {
                this.copyExtras(temp.path().resolve("hone-extra"));
                jaxec = jaxec.withEnv("EXTRA", temp.path().resolve("hone-extra").toString());
            }
            if (this.includes != null && this.includes.length > 0) {
                jaxec = jaxec.withEnv(
                    "INCLUDES",
                    OptimizeMojo.localPaths(this.target.toString(), this.includes)
                );
            }
            if (this.excludes != null && this.excludes.length > 0) {
                jaxec = jaxec.withEnv(
                    "EXCLUDES",
                    OptimizeMojo.localPaths(this.target.toString(), this.excludes)
                );
            }
            if (this.cache != null) {
                jaxec = jaxec.withEnv("EO_CACHE", this.cache.getAbsolutePath());
            }
            jaxec = jaxec.withEnv("JEO_VERSION", this.jeo());
            jaxec.exec();
        }
    }

    private Jaxec session(final Jaxec input) {
        Jaxec jaxec = input
            .withEnv("OFFLINE", Boolean.toString(this.session.isOffline())).withEnv(
                "LOCAL_REPO",
                this.session.getRequest().getLocalRepositoryPath().getAbsolutePath()
            );
        final File settings = this.session.getRequest().getUserSettingsFile();
        if (settings != null && settings.exists()) {
            jaxec = jaxec.withEnv("SETTINGS", settings.getAbsolutePath());
        }
        return jaxec;
    }

    private String jeo() throws IOException {
        String ver = this.jeoVersion;
        if (ver == null || ver.isEmpty()) {
            ver = new IoCheckedText(
                new TextOf(
                    new ResourceOf(
                        "org/eolang/hone/default-jeo-version.txt"
                    )
                )
            ).asString().trim();
            Logger.info(this, "JEO version is not set, we use the default one: %s", ver);
        }
        return ver;
    }

    /**
     * C library interface for getting user IDs.
     *
     * <p>This interface uses JNA (Java Native Access)
     * to call native C functions.</p>
     *
     * @since 0.6.0
     */
    public interface CLibrary extends Library {

        /**
         * Instance of the C library.
         *
         * <p>This is used to access native methods.</p>
         */
        OptimizeMojo.CLibrary INSTANCE = Native.load("c", OptimizeMojo.CLibrary.class);

        /**
         * Get the user ID of the calling process.
         *
         * @return The user ID
         */
        int getuid();

        /**
         * Get the effective user ID of the calling process.
         *
         * @return The effective user ID
         */
        int geteuid();

        /**
         * Get the group ID of the calling process.
         *
         * @return The group ID
         */
        int getgid();
    }
}
