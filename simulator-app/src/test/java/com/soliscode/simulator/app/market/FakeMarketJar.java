/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Writes an executable jar that stands in for the market's ({@link FakeMarketMain}), for tests that start the
 * market as a process of its own without the market's release.
 */
public final class FakeMarketJar {

    private FakeMarketJar() { }

    /** What the stand-in does once started. */
    public enum Mode {
        /** Writes its readiness file and runs until stopped. */
        READY,
        /** Writes its readiness file, runs half a second, and exits with {@link FakeMarketMain#EXIT_STATUS}. */
        READY_THEN_EXIT,
        /** Exits at once with {@link FakeMarketMain#EXIT_STATUS}. */
        EXIT,
        /** Runs until stopped, never ready. */
        HANG
    }

    /**
     * Write the jar.
     *
     * @param jar  where to write it
     * @param mode what it does once started
     * @return {@code jar}
     * @throws IOException if it cannot be written
     */
    public static Path write(final Path jar, final Mode mode) throws IOException {
        final Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, FakeMarketMain.class.getName());
        final String entry = FakeMarketMain.class.getName().replace('.', '/') + ".class";
        try (OutputStream out = Files.newOutputStream(jar);
             JarOutputStream jarOut = new JarOutputStream(out, manifest);
             InputStream in = Objects.requireNonNull(
                     FakeMarketMain.class.getClassLoader().getResourceAsStream(entry), entry)) {
            jarOut.putNextEntry(new JarEntry(entry));
            in.transferTo(jarOut);
            jarOut.closeEntry();
            jarOut.putNextEntry(new JarEntry(FakeMarketMain.MODE_RESOURCE));
            jarOut.write(mode.name().getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
        }
        return jar;
    }
}
