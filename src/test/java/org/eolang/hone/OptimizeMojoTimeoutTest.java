/*
 * SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
 * SPDX-License-Identifier: MIT
 */
package org.eolang.hone;

import com.yegor256.Jaxec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * Test case for the per-file timeout of {@code rewrite.sh}.
 *
 * @since 0.6.1
 */
@SuppressWarnings("JTCOP.RuleEveryTestHasProductionClass")
final class OptimizeMojoTimeoutTest {

    @Test
    void sweepsTempFilesOfKilledWorker() throws Exception {
        try (Mktemp temp = new Mktemp()) {
            MatcherAssert.assertThat(
                "a worker killed by the timeout must not leave its temp files behind",
                OptimizeMojoTimeoutTest.timeout(temp.path(), "find . -name '*.tmp.*'"),
                Matchers.emptyString()
            );
        }
    }

    @Test
    void writesAnUnchangedRowForATimedOutFile() throws Exception {
        try (Mktemp temp = new Mktemp()) {
            MatcherAssert.assertThat(
                "a file that ran out of time must get one statistics row, with nothing changed (see #1211)",
                OptimizeMojoTimeoutTest.timeout(temp.path(), "cat hone-statistics-classes.csv"),
                Matchers.equalTo(String.format("1/1,\"a/a.phi\",\"b/a.phi\",0,0%n"))
            );
        }
    }

    @Test
    void sweepsTheSplitWalkScratchOfKilledWorker() throws Exception {
        try (Mktemp temp = new Mktemp()) {
            MatcherAssert.assertThat(
                "a worker killed inside the first half of the split walk must not leave the .pre document, the temp file of its atomic_write or the re-mint scratch behind (see #1233)",
                OptimizeMojoTimeoutTest.splitTimeout(
                    temp.path(),
                    "find . \\( -name 'a.phi.pre*' -o -name 'a.phi.remint*' \\)"
                ),
                Matchers.emptyString()
            );
        }
    }

    private static String splitTimeout(final Path home, final String check)
        throws Exception {
        final Path phino = home.resolve("phino");
        Files.write(
            phino,
            String.join(
                String.format("%n"),
                "#!/usr/bin/env bash",
                "hang=0",
                "for arg in \"${@}\"; do",
                "  case \"${arg}\" in",
                "    --rule=*) hang=1 ;;",
                "  esac",
                "done",
                "if [ \"${hang}\" -eq 1 ]; then",
                "  touch b/a.phi.pre b/a.phi.pre.tmp.111 b/a.phi.pre.remint.222 b/a.phi.pre.remint.log b/a.phi.remint.333 b/a.phi.remint.log",
                "  echo partial",
                "  sleep 30",
                "fi",
                "echo partial",
                ""
            ).getBytes(StandardCharsets.UTF_8)
        );
        if (!phino.toFile().setExecutable(true)) {
            throw new IllegalStateException("Can't make the fake phino executable");
        }
        return OptimizeMojoTimeoutTest.runWithTimeout(
            home,
            check,
            String.format("%1$s/501-a.phr %1$s/511-b.phr", home)
        );
    }

    private static String timeout(final Path home, final String check) throws Exception {
        final Path phino = home.resolve("phino");
        Files.write(
            phino,
            String.format("#!/usr/bin/env bash%necho partial%nsleep 30%n")
                .getBytes(StandardCharsets.UTF_8)
        );
        if (!phino.toFile().setExecutable(true)) {
            throw new IllegalStateException("Can't make the fake phino executable");
        }
        return OptimizeMojoTimeoutTest.runWithTimeout(
            home,
            check,
            String.format("%1$s/simple.phr", home)
        );
    }

    private static String runWithTimeout(
        final Path home,
        final String check,
        final String rules
    ) throws Exception {
        Files.write(home.resolve("in.xmir"), "<xmir/>".getBytes(StandardCharsets.UTF_8));
        return new Jaxec(
            "bash", "-c",
            String.format(
                String.join(
                    String.format("%n"),
                    "set -e",
                    "export PATH=%1$s:${PATH} TARGET=%1$s HONE_RULES=\"%2$s\"",
                    "export HONE_MAX_CYCLES=1 HONE_MAX_DEPTH=1 HONE_SMALL_STEPS=false",
                    "export HONE_STATISTICS=true HONE_VERBOSE=false HONE_DEBUG=false",
                    "export HONE_TIMEOUT=1 HONE_KILL_GRACE=1",
                    "cd %1$s",
                    "bash %3$s rewrite_with_timeout 1/1 a/a.phi b/a.phi in.xmir c/a.xmir > /dev/null",
                    "%4$s"
                ),
                home,
                rules,
                Paths.get(
                    "src/main/resources/org/eolang/hone/scaffolding/rewrite.sh"
                ).toAbsolutePath(),
                check
            )
        ).exec().stdout();
    }
}
