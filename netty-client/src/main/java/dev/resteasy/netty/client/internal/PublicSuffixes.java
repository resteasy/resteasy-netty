/*
 * Copyright The RESTEasy Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.resteasy.netty.client.internal;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The public suffixes of the <a href="https://publicsuffix.org/">Public Suffix List</a>, such as {@code com},
 * {@code co.uk} or {@code github.io}, under which a cookie must not be set for the suffix itself.
 * <p>
 * The list is bundled as {@code public_suffix_list.dat} next to this class, with both its ICANN and private sections.
 * Rules are matched in their ASCII form, so a host name in punycode matches a rule written in Unicode.
 * </p>
 * <p>
 * Instances are immutable and safe to share between threads.
 * </p>
 *
 * @author <a href="mailto:jperkins@ibm.com">James R. Perkins</a>
 */
final class PublicSuffixes {
    private static final String RESOURCE = "public_suffix_list.dat";

    private final Set<String> rules;
    private final Set<String> wildcards;
    private final Set<String> exceptions;

    private PublicSuffixes(final Set<String> rules, final Set<String> wildcards, final Set<String> exceptions) {
        this.rules = rules;
        this.wildcards = wildcards;
        this.exceptions = exceptions;
    }

    /**
     * Returns the suffixes of the bundled list. The list is read once, on the first call.
     *
     * @return the bundled suffixes
     *
     * @throws UncheckedIOException if the bundled list cannot be read
     */
    static PublicSuffixes bundled() {
        return Bundled.INSTANCE;
    }

    /**
     * Returns whether a domain is a public suffix. A domain of one label, such as {@code com} or an unlisted top-level
     * domain, is a public suffix, by the list's default rule {@code *}.
     *
     * @param domain the domain, without a leading or trailing dot. Case is ignored.
     *
     * @return {@code true} if the domain is a public suffix
     */
    boolean isPublicSuffix(final String domain) {
        final String name = ascii(domain);
        if (name == null || name.isEmpty()) {
            return false;
        }
        // An exception rule makes the domain registrable, even under a wildcard rule
        if (exceptions.contains(name)) {
            return false;
        }
        if (rules.contains(name)) {
            return true;
        }
        final int dot = name.indexOf('.');
        if (dot < 0) {
            return true;
        }
        return wildcards.contains(name.substring(dot + 1));
    }

    private static void add(final Set<String> rules, final String rule) {
        final String name = ascii(rule);
        if (name != null && !name.isEmpty()) {
            rules.add(name);
        }
    }

    // The lower-case ASCII form, or null if the name is not a valid host name
    private static String ascii(final String name) {
        try {
            return IDN.toASCII(name, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static final class Bundled {
        private static final PublicSuffixes INSTANCE = load();

        private static PublicSuffixes load() {
            try (InputStream in = PublicSuffixes.class.getResourceAsStream(RESOURCE)) {
                if (in == null) {
                    throw new UncheckedIOException(new IOException("The bundled %s is missing".formatted(RESOURCE)));
                }
                return read(new InputStreamReader(in, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        // Reads the Public Suffix List format: one rule per line, // comments, *. wildcard rules and ! exception rules
        private static PublicSuffixes read(final Reader reader) throws IOException {
            final Set<String> rules = new HashSet<>();
            final Set<String> wildcards = new HashSet<>();
            final Set<String> exceptions = new HashSet<>();
            final BufferedReader lines = new BufferedReader(reader);
            String line;
            while ((line = lines.readLine()) != null) {
                // A rule ends at the first whitespace
                final String rule = line.strip().split("\\s", 2)[0];
                if (rule.isEmpty() || rule.startsWith("//")) {
                    continue;
                }
                if (rule.startsWith("!")) {
                    add(exceptions, rule.substring(1));
                } else if (rule.startsWith("*.")) {
                    add(wildcards, rule.substring(2));
                } else {
                    add(rules, rule);
                }
            }
            return new PublicSuffixes(Set.copyOf(rules), Set.copyOf(wildcards), Set.copyOf(exceptions));
        }
    }
}
