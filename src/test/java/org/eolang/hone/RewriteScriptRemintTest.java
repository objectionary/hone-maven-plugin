/*
 * SPDX-FileCopyrightText: Copyright (c) 2024-2026 Objectionary.com
 * SPDX-License-Identifier: MIT
 */
package org.eolang.hone;

import com.yegor256.Jaxec;
import com.yegor256.Mktmp;
import com.yegor256.MktmpResolver;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
@SuppressWarnings("JTCOP.RuleEveryTestHasProductionClass")
final class RewriteScriptRemintTest {

    @Test
    @SuppressWarnings("PMD.UnitTestContainsTooManyAsserts")
    void remintsATakenMintWithAllOfItsBindings(@Mktmp final Path temp)
        throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            String.join(
                "\n",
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
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "the taken mint must be retried with the very next free suffix",
            log,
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
            after.split("target-method ↦ \"distill_501_Foo_8153\"", -1).length - 1,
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
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixtureWithMethods(
                "distill_501_Foo_8152",
                "distill_501_Foo_8153"
            )
        );
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "a candidate the class also owns must not be taken either",
            log,
            Matchers.containsString(
                "Re-minted taken target-method distill_501_Foo_8152 as distill_501_Foo_8154"
            )
        );
    }

    @Test
    void leavesAnUntakenMintAlone(@Mktmp final Path temp) throws IOException {
        final Path doc = RewriteScriptRemintTest.write(
            temp,
            RewriteScriptRemintTest.fixtureWithMethods("run")
        );
        final String before = Files.readString(doc, StandardCharsets.UTF_8);
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "an untaken mint must not be touched, so nothing is logged",
            log,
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
                "\n",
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
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "a field or an inner-class record sharing the name is legal bytecode, so the mint stays",
            log,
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
            RewriteScriptRemintTest.fixture("distill_501_method", "distill_501_method")
        );
        final String log = RewriteScriptRemintTest.remint(doc);
        MatcherAssert.assertThat(
            "the log must say the value was left as is",
            log,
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

    /**
     * A class that declares the given method names and carries one minted
     * {@code target-method} of <code>distill_501_Foo_8152</code> in its body.
     *
     * @param names Method names the class declares
     * @return The phi document
     */
    private static String fixtureWithMethods(final String... names) {
        return RewriteScriptRemintTest.fixture("distill_501_Foo_8152", names);
    }

    /**
     * A class that declares the given method names and carries one minted
     * {@code target-method} of the given value in its body.
     *
     * @param mint The minted name in the target-method binding
     * @param names Method names the class declares
     * @return The phi document
     */
    private static String fixture(final String mint, final String... names) {
        final StringBuilder methods = new StringBuilder(0);
        for (final String name : names) {
            methods.append(
                String.join(
                    "\n",
                    "    jm$" + name + " ↦ ⟦",
                    "      φ ↦ Φ.jeo.method,",
                    "      modifiers ↦ ⟦ φ ↦ Φ.jeo.modifiers, static ↦ Φ.true ⟧,",
                    "      name ↦ \"" + name + "\",",
                    "      descriptor ↦ \"(JLjava/util/function/LongConsumer;)V\",",
                    "      body ↦ ⟦ φ ↦ Φ.jeo.seq.of0 ⟧",
                    "    ⟧,"
                )
            ).append('\n');
        }
        return String.join(
            "\n",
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
            "          target-method ↦ \"" + mint + "\",",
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

    /**
     * Runs the {@code remint_taken_methods} function of {@code rewrite.sh}
     * over the given document, in place.
     *
     * @param doc The phi document to re-mint
     * @return What the function logged to stdout
     * @throws IOException If the script cannot be read
     */
    private static String remint(final Path doc) throws IOException {
        final String text = Files.readString(
            Paths.get("src/main/resources/org/eolang/hone/scaffolding/rewrite.sh"),
            StandardCharsets.UTF_8
        ).replace("\r\n", "\n");
        final int start = text.indexOf("function remint_taken_methods {");
        if (start < 0) {
            throw new IllegalStateException(
                "rewrite.sh does not define remint_taken_methods any more"
            );
        }
        final int end = text.indexOf("\n}\n", start) + 3;
        final String funcs = text.substring(start, end);
        return new Jaxec(
            "bash", "-c",
            String.format("%s%nremint_taken_methods \"${DOC}\"", funcs).replace("\r\n", "\n")
        ).withEnv("DOC", doc.toString())
            .withCheck(false)
            .execUnsafe()
            .stdout();
    }

    /**
     * Writes the given text to a file in the temporary directory.
     *
     * @param temp Where to write
     * @param content The text
     * @return The path written
     * @throws IOException If writing fails
     */
    private static Path write(final Path temp, final String content)
        throws IOException {
        final Path doc = temp.resolve("Doc.phi");
        Files.write(doc, content.getBytes(StandardCharsets.UTF_8));
        return doc;
    }
}
