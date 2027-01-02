/*
 * SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
 * SPDX-License-Identifier: MIT
 */
package org.eolang.hone;

import com.yegor256.Jaxec;
import com.yegor256.Mktmp;
import com.yegor256.MktmpResolver;
import com.yegor256.Result;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Test case for the {@code remint_taken_methods} function of
 * {@code rewrite.sh}, which retries a minted {@code target-method} name that
 * the class being optimized already declares as a method, before rules 511
 * and 512 materialize it (see #1233 and the review on #1445).
 *
 * @since 0.42.0
 */
@ExtendWith(MktmpResolver.class)
@SuppressWarnings({
    "JTCOP.RuleEveryTestHasProductionClass",
    "PMD.UnitTestContainsTooManyAsserts"
})
final class RewriteScriptRemintTest {

    @Test
    void remintsATakenMintWithAllOfItsBindings(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jm$distill_501_Foo_8152 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                "      name ↦ \"distill_501_Foo_8152\",",
                "      descriptor ↦ \"(JLjava/util/function/LongConsumer;)V\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                "    ⟧,",
                "    jm$run ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                "      name ↦ \"run\",",
                "      descriptor ↦ \"()J\",",
                "      body ↦ ⟦",
                "        φ ↦ Φ.jeo.seq.of0,",
                "        target ↦ ⟦",
                "          φ ↦ Φ.hone.mapMulti,",
                "          target-method ↦ \"distill_501_Foo_8152\",",
                "          captured ↦ \"\"",
                "        ⟧,",
                "        lambda ↦ ⟦",
                "          φ ↦ Φ.hone.distill-lambda,",
                "          target-method ↦ \"distill_501_Foo_8152\",",
                "          body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                "        ⟧",
                "      ⟧",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        MatcherAssert.assertThat(
            "the taken mint must be retried with the very next free suffix",
            RewriteScriptRemintTest.remint(doc),
            Matchers.containsString(
                "Re-minted taken target-method distill_501_Foo_8152 as distill_501_Foo_8153"
            )
        );
        final String after = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "every binding of one firing must carry the same fresh name",
            after.contains("target-method ↦ \"distill_501_Foo_8153\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "the fresh name must appear once per binding, so twice here",
            RewriteScriptRemintTest.occurrences(
                after,
                "target-method ↦ \"distill_501_Foo_8153\""
            ),
            Matchers.is(2)
        );
        MatcherAssert.assertThat(
            "the method the class declares must keep its name",
            after.contains("name ↦ \"distill_501_Foo_8152\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "the taken name must not survive in any target-method binding",
            after.contains("target-method ↦ \"distill_501_Foo_8152\""),
            Matchers.is(false)
        );
    }

    @Test
    void retriesPastTakenCandidates(@Mktmp final Path temp) throws IOException {
        MatcherAssert.assertThat(
            "a candidate the class also owns must not be taken either",
            RewriteScriptRemintTest.remint(
                RewriteScriptRemintTest.write(
                    temp,
                    RewriteScriptRemintTest.fixture(
                        "distill_501_Foo_8152",
                        "distill_501_Foo_8152",
                        "distill_501_Foo_8153"
                    )
                )
            ),
            Matchers.containsString(
                "Re-minted taken target-method distill_501_Foo_8152 as distill_501_Foo_8154"
            )
        );
    }

    @Test
    void leavesAnUntakenMintAlone(@Mktmp final Path temp) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixture("distill_501_Foo_8152", "run")
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "an untaken mint must not be touched, so nothing is logged",
            RewriteScriptRemintTest.remint(doc),
            Matchers.emptyString()
        );
        MatcherAssert.assertThat(
            "an untaken mint must leave the document byte-identical",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.is(before)
        );
    }

    @Test
    void ignoresNamesThatAreNotMethods(@Mktmp final Path temp) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jf$distill_501_Foo_8152 ↦ ⟦",
                "      φ ↦ Φ.jeo.field,",
                "      name ↦ \"distill_501_Foo_8152\",",
                "      descriptor ↦ \"I\"",
                "    ⟧,",
                "    a1 ↦ ⟦",
                "      φ ↦ Φ.jeo.inner-class,",
                "      name ↦ \"distill_501_Foo_8152\",",
                "      inner ↦ \"distill_501_Foo_8152\"",
                "    ⟧,",
                "    jm$run ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                "      name ↦ \"run\",",
                "      descriptor ↦ \"()J\",",
                "      body ↦ ⟦",
                "        φ ↦ Φ.jeo.seq.of0,",
                "        target ↦ ⟦",
                "          φ ↦ Φ.hone.mapMulti,",
                "          target-method ↦ \"distill_501_Foo_8152\",",
                "          captured ↦ \"\"",
                "        ⟧",
                "      ⟧",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        MatcherAssert.assertThat(
            "a field or an inner-class record sharing the name is legal bytecode, so the mint stays",
            RewriteScriptRemintTest.remint(doc),
            Matchers.emptyString()
        );
        MatcherAssert.assertThat(
            "the mint must survive untouched when no method owns its name",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.containsString("target-method ↦ \"distill_501_Foo_8152\"")
        );
    }

    @Test
    void keepsAMintWithoutSuffixUntouched(@Mktmp final Path temp) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixture(
                "distill_501_method",
                "distill_501_method"
            )
        );
        MatcherAssert.assertThat(
            "the log must say the value was left as is",
            RewriteScriptRemintTest.remint(doc),
            Matchers.containsString(
                "does not carry a mint suffix, left as is"
            )
        );
        MatcherAssert.assertThat(
            "a value the pass does not understand must not be rewritten",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.containsString("target-method ↦ \"distill_501_method\"")
        );
    }

    @Test
    void givesConvergingMintsDistinctReplacements(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixtureWithTwoMints(
                "distill_501_Foo_8152",
                "distill_501_Foo_8153",
                "distill_501_Foo_8152",
                "distill_501_Foo_8153"
            )
        );
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "the first taken mint must be retried past both occupied names",
            log,
            Matchers.containsString(
                "Re-minted taken target-method distill_501_Foo_8152 as distill_501_Foo_8154"
            )
        );
        MatcherAssert.assertThat(
            "the second taken mint starts at the same suffix and must not land on the name the first retry already chose",
            log,
            Matchers.containsString(
                "Re-minted taken target-method distill_501_Foo_8153 as distill_501_Foo_8155"
            )
        );
        final String after = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "the replacement of the first mint must appear exactly once",
            RewriteScriptRemintTest.occurrences(
                after,
                "target-method ↦ \"distill_501_Foo_8154\""
            ),
            Matchers.is(1)
        );
        MatcherAssert.assertThat(
            "two materialized lambdas with one descriptor would recreate the duplicate-method failure of #1233, so the second replacement must take the next free suffix",
            RewriteScriptRemintTest.occurrences(
                after,
                "target-method ↦ \"distill_501_Foo_8155\""
            ),
            Matchers.is(1)
        );
    }

    @Test
    void failsWithoutReplacingTheDocumentWhenTheSuffixSpaceIsTaken(
        @Mktmp final Path temp
    ) throws IOException {
        final String[] names = new String[10_000];
        for (int pos = 0; pos < names.length; ++pos) {
            names[pos] = String.format("distill_501_Foo_%04d", pos);
        }
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixture("distill_501_Foo_8152", names)
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        final Result result = RewriteScriptRemintTest.remintResult(doc);
        MatcherAssert.assertThat(
            "a class may declare every name of the suffix namespace, and leaving the taken value in place would let the materializers create a duplicate method, so the pass must fail",
            result.code(),
            Matchers.not(Matchers.equalTo(0))
        );
        MatcherAssert.assertThat(
            "the failure must say which value it refused to re-mint",
            result.stdout() + result.stderr(),
            Matchers.containsString(
                "no free mint candidate for distill_501_Foo_8152 in the four-digit suffix namespace of distill_501_Foo_, refusing to re-mint"
            )
        );
        MatcherAssert.assertThat(
            "a failed pass must leave the document it was given intact",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.is(before)
        );
    }

    @Test
    void remintsATakenLambdaFamilyMintWithItsCallSites(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jm$lambda$hone$1038152 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 8.0,",
                "      name ↦ \"lambda$hone$1038152\",",
                "      descriptor ↦ \"(Ljava/lang/Double;)I\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                "    ⟧,",
                "    a1 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 4106.0,",
                "      descriptor ↦ \"(Ljava/lang/Double;)I\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧,",
                "      name ↦ \"lambda$hone$1038152\"",
                "    ⟧,",
                "    jm$run ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 9.0,",
                "      name ↦ \"run\",",
                "      descriptor ↦ \"([Ljava/lang/String;)V\",",
                "      body ↦ ⟦",
                "        φ ↦ Φ.jeo.seq.of,",
                "        call ↦ ⟦",
                "          φ ↦ Φ.jeo.opcode.invokestatic,",
                "          i2 ↦ \"Foo\",",
                "          i3 ↦ \"lambda$hone$1038152\",",
                "          i4 ↦ \"(Ljava/lang/Double;)I\"",
                "        ⟧,",
                "        const ↦ ⟦",
                "          φ ↦ Φ.jeo.opcode.ldc,",
                "          i1 ↦ \"lambda$hone$1038152\"",
                "        ⟧",
                "      ⟧",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "the taken method-name mint must be retried like the target-method ones",
            RewriteScriptRemintTest.remint(doc),
            Matchers.containsString(
                "Re-minted taken method name lambda$hone$1038152 as lambda$hone$1038153"
            )
        );
        final String after = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "the rule-minted synthetic method must carry the fresh name",
            after.contains("name ↦ \"lambda$hone$1038153\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "the call site must follow the renamed method",
            after.contains("i3 ↦ \"lambda$hone$1038153\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "the hand-written method is never synthetic, so it must keep its name",
            after.contains("name ↦ \"lambda$hone$1038152\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "its entry key carries the same name and must stay untouched",
            after.contains("jm$lambda$hone$1038152 ↦ ⟦"),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "a plain constant that merely spells the mint is not a call site and must stay as is",
            after.contains("i1 ↦ \"lambda$hone$1038152\""),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "the fresh name must appear exactly twice: the method and its call site",
            RewriteScriptRemintTest.occurrences(
                after,
                "lambda$hone$1038153"
            ),
            Matchers.is(2)
        );
        MatcherAssert.assertThat(
            "the old name must survive only on the hand-written method and its entry key",
            RewriteScriptRemintTest.occurrences(
                before,
                "lambda$hone$1038152"
            ),
            Matchers.is(5)
        );
    }

    @Test
    void remintsATakenFlatadaptAdapterAndItsHandleReference(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jm$flatadapt_4555943 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 8.0,",
                "      name ↦ \"flatadapt_4555943\",",
                "      descriptor ↦ \"(Ljava/lang/Integer;Ljava/util/function/Consumer;)V\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                "    ⟧,",
                "    a1 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 4106.0,",
                "      descriptor ↦ \"(Ljava/lang/Integer;Ljava/util/function/Consumer;)V\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧,",
                "      name ↦ \"flatadapt_4555943\"",
                "    ⟧,",
                "    jm$run ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 9.0,",
                "      name ↦ \"run\",",
                "      descriptor ↦ \"([Ljava/lang/String;)V\",",
                "      body ↦ ⟦",
                "        φ ↦ Φ.jeo.seq.of,",
                "        target ↦ ⟦",
                "          φ ↦ Φ.hone.mapMulti,",
                "          indy ↦ ⟦",
                "            φ ↦ Φ.jeo.opcode.invokedynamic,",
                "            i6 ↦ ⟦",
                "              φ ↦ Φ.jeo.handle,",
                "              i1 ↦ 6.0,",
                "              i2 ↦ \"Foo\",",
                "              i3 ↦ \"flatadapt_4555943\",",
                "              i4 ↦ \"(Ljava/lang/Integer;Ljava/util/function/Consumer;)V\"",
                "            ⟧",
                "          ⟧,",
                "          target ↦ ⟦",
                "            handle ↦ 6.0,",
                "            class ↦ \"Foo\",",
                "            method ↦ \"flatadapt_4555943\",",
                "            signature ↦ \"(Ljava/lang/Integer;Ljava/util/function/Consumer;)V\"",
                "          ⟧",
                "        ⟧",
                "      ⟧",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        MatcherAssert.assertThat(
            "the taken adapter name must be retried like the other mints",
            RewriteScriptRemintTest.remint(doc),
            Matchers.containsString(
                "Re-minted taken method name flatadapt_4555943 as flatadapt_4555944"
            )
        );
        final String after = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "both handle spellings the pipeline produces must follow the rename",
            RewriteScriptRemintTest.occurrences(
                after,
                "flatadapt_4555944"
            ),
            Matchers.is(3)
        );
        MatcherAssert.assertThat(
            "the hand-written adapter must keep its name",
            after.contains("name ↦ \"flatadapt_4555943\""),
            Matchers.is(true)
        );
    }

    @Test
    void leavesAHandWrittenFamilyNameUntouchedWhenNoMintCarriesIt(
        @Mktmp final Path temp
    ) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jm$lambda$hone$1038152 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 8.0,",
                "      name ↦ \"lambda$hone$1038152\",",
                "      descriptor ↦ \"(Ljava/lang/Double;)I\",",
                "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "a hand-written method that no rule minted against must not be touched",
            RewriteScriptRemintTest.remint(doc),
            Matchers.emptyString()
        );
        MatcherAssert.assertThat(
            "the document must stay byte-identical",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.is(before)
        );
    }

    @Test
    void leavesAnUntakenFamilyMintByteIdentical(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    a1 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 4106.0,",
                "      name ↦ \"lambda$hone$1038152\"",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        MatcherAssert.assertThat(
            "the own name of a mint is declared by the mint itself and not by the user, so nothing collides and nothing is logged",
            RewriteScriptRemintTest.remint(doc),
            Matchers.emptyString()
        );
        MatcherAssert.assertThat(
            "the document must stay byte-identical",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.is(before)
        );
    }

    @Test
    void refusesWhenTwoSyntheticBlocksCarryTheSameTakenMint(
        @Mktmp final Path temp
    ) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                String.format("%n"),
                "⟦",
                "  j$Foo ↦ ⟦",
                "    φ ↦ Φ.jeo.class,",
                "    name ↦ \"Foo\",",
                "    jm$lambda$hone$1038152 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 8.0,",
                "      name ↦ \"lambda$hone$1038152\"",
                "    ⟧,",
                "    a1 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 4106.0,",
                "      name ↦ \"lambda$hone$1038152\"",
                "    ⟧,",
                "    a2 ↦ ⟦",
                "      φ ↦ Φ.jeo.method,",
                "      access ↦ 4106.0,",
                "      name ↦ \"lambda$hone$1038152\"",
                "    ⟧",
                "  ⟧,",
                "  λ ⤍ Package",
                "⟧",
                ""
            )
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        final Result result = RewriteScriptRemintTest.remintResult(doc);
        MatcherAssert.assertThat(
            "two synthetic blocks with one taken name cannot be told apart from their references, so the pass must fail rather than guess",
            result.code(),
            Matchers.not(Matchers.equalTo(0))
        );
        MatcherAssert.assertThat(
            "the failure must name the value it refused",
            result.stdout() + result.stderr(),
            Matchers.containsString(
                "two synthetic methods declare the taken mint lambda$hone$1038152, refusing to re-mint"
            )
        );
        MatcherAssert.assertThat(
            "a failed pass must leave the document it was given intact",
            Files.readString(doc, StandardCharsets.UTF_8),
            Matchers.is(before)
        );
    }

    private static String fixture(final String mint, final String... names) {
        final StringBuilder methods = new StringBuilder();
        for (final String name : names) {
            methods.append(
                String.join(
                    String.format("%n"),
                    String.format("    jm$%s ↦ ⟦", name),
                    "      φ ↦ Φ.jeo.method,",
                    "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                    String.format("      name ↦ \"%s\",", name),
                    "      descriptor ↦ \"(JLjava/util/function/LongConsumer;)V\",",
                    "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                    "    ⟧,"
                )
            ).append('\n');
        }
        return String.join(
            String.format("%n"),
            "⟦",
            "  j$Foo ↦ ⟦",
            "    φ ↦ Φ.jeo.class,",
            "    name ↦ \"Foo\",",
            methods.toString(),
            "    jm$run ↦ ⟦",
            "      φ ↦ Φ.jeo.method,",
            "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
            "      name ↦ \"run\",",
            "      descriptor ↦ \"()J\",",
            "      body ↦ ⟦",
            "        φ ↦ Φ.jeo.seq.of0,",
            "        target ↦ ⟦",
            "          φ ↦ Φ.hone.mapMulti,",
            String.format("          target-method ↦ \"%s\",", mint),
            "          captured ↦ \"\"",
            "        ⟧",
            "      ⟧",
            "    ⟧",
            "  ⟧,",
            "  λ ⤍ Package",
            "⟧",
            ""
        );
    }

    private static String fixtureWithTwoMints(
        final String first,
        final String second,
        final String... names
    ) {
        final StringBuilder methods = new StringBuilder();
        for (final String name : names) {
            methods.append(
                String.join(
                    String.format("%n"),
                    String.format("    jm$%s ↦ ⟦", name),
                    "      φ ↦ Φ.jeo.method,",
                    "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                    String.format("      name ↦ \"%s\",", name),
                    "      descriptor ↦ \"(JLjava/util/function/LongConsumer;)V\",",
                    "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                    "    ⟧,"
                )
            ).append('\n');
        }
        return String.join(
            String.format("%n"),
            "⟦",
            "  j$Foo ↦ ⟦",
            "    φ ↦ Φ.jeo.class,",
            "    name ↦ \"Foo\",",
            methods.toString(),
            "    jm$run ↦ ⟦",
            "      φ ↦ Φ.jeo.method,",
            "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
            "      name ↦ \"run\",",
            "      descriptor ↦ \"()J\",",
            "      body ↦ ⟦",
            "        φ ↦ Φ.jeo.seq.of0,",
            "        target ↦ ⟦",
            "          φ ↦ Φ.hone.mapMulti,",
            String.format("          target-method ↦ \"%s\",", first),
            "          captured ↦ \"\"",
            "        ⟧,",
            "        lambda ↦ ⟦",
            "          φ ↦ Φ.hone.distill-lambda,",
            String.format("          target-method ↦ \"%s\",", second),
            "          body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
            "        ⟧",
            "      ⟧",
            "    ⟧",
            "  ⟧,",
            "  λ ⤍ Package",
            "⟧",
            ""
        );
    }

    private static String remint(final Path doc) throws IOException {
        return RewriteScriptRemintTest.remintResult(doc).stdout();
    }

    private static Result remintResult(final Path doc) throws IOException {
        final Pattern function = Pattern.compile(
            "function remint_taken_methods \\{.*?\\n}",
            Pattern.DOTALL
        );
        final Matcher finder = function.matcher(
            Files.readString(
                Paths.get("src/main/resources/org/eolang/hone/scaffolding/rewrite.sh"),
                StandardCharsets.UTF_8
            ).replace(String.valueOf('\r'), "")
        );
        if (!finder.find()) {
            throw new IllegalStateException(
                "rewrite.sh does not define remint_taken_methods any more"
            );
        }
        final Path funcs = Files.createTempFile("remint-funcs", ".sh");
        try {
            Files.write(
                funcs,
                String.format(
                    "%s%nremint_taken_methods \"${DOC}\"%n",
                    finder.group()
                ).getBytes(StandardCharsets.UTF_8)
            );
            return new Jaxec("bash", funcs.toString())
                .withEnv("DOC", doc.toString())
                .withCheck(false)
                .execUnsafe();
        } finally {
            Files.deleteIfExists(funcs);
        }
    }

    private static Path write(final Path temp, final String content)
        throws IOException {
        final Path doc = temp.resolve("Doc.phi");
        Files.write(doc, content.getBytes(StandardCharsets.UTF_8));
        return doc;
    }

    private static int occurrences(final String doc, final String value) {
        return Pattern.compile(value, Pattern.LITERAL).split(doc, -1).length - 1;
    }
}
