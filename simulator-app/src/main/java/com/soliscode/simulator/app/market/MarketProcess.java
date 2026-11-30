/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.soliscode.simulator.config.Deployment.MarketLaunch;

/**
 * A market the simulator has started as a child process (F-010 R-05,
 * R-07): the market's executable jar, run by this JVM's own {@code
 * java}, with a configuration written by {@link MarketConfiguration}.
 * It is reached only over FIX, like any other market; no market class
 * is on the simulator's classpath.
 *
 * <p>The market is ready when it writes its readiness file (market
 * release 1.0.4), not when its ports open: it binds its acceptors
 * before it has finished recovering. A port it is given as 0 it chooses
 * itself, and the readiness file gives the ports it bound (market
 * release 0.1.18): those are the ones the run uses. It is stopped with {@code SIGTERM},
 * which it answers by logging its sessions out and exiting, and killed
 * if it has not exited within the stop timeout.
 *
 * <p>Everything the market writes goes under the run directory: its
 * output to {@value #LOG}, its process id to {@value #PID}, its
 * configuration to {@value #CONFIGURATION}, and its readiness file and
 * working files under {@value #VENUE}.
 */
public final class MarketProcess implements AutoCloseable {

    /** The market's configuration, in the run directory. */
    public static final String CONFIGURATION = "market.yml";
    /** The market's output, in the run directory. */
    public static final String LOG = "market.log";
    /** The market's process id, in the run directory. */
    public static final String PID = "market.pid";
    /** The directory under the run directory for the market's readiness file and working files. */
    public static final String VENUE = "venue";
    /** How many lines of the market's log a failure shows. */
    public static final int LOG_TAIL_LINES = 20;

    private static final Logger LOGGER = LoggerFactory.getLogger(MarketProcess.class);
    private static final long POLL_MILLIS = 100L;
    private static final List<String> JVM_FLAGS = List.of(
            // What the market's Agrona, Aeron, and Artio need (the market's standalone-venue.md).
            "--enable-preview",
            "--sun-misc-unsafe-memory-access=allow",
            "-XX:+EnableDynamicAgentLoading",
            "--add-exports", "java.base/jdk.internal.ref=ALL-UNNAMED",
            "--add-opens", "java.base/jdk.internal.misc=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang.reflect=ALL-UNNAMED",
            "--add-opens", "java.base/java.lang=ALL-UNNAMED");

    private final Process process;
    private final Path runDirectory;
    private final MarketConfiguration.Ports ports;
    private final long stopTimeoutNanos;
    private volatile boolean stopping;

    private MarketProcess(final Process processArg, final Path runDirectoryArg,
                          final MarketConfiguration.Ports portsArg, final long stopTimeoutNanosArg) {
        this.process = processArg;
        this.runDirectory = runDirectoryArg;
        this.ports = portsArg;
        this.stopTimeoutNanos = stopTimeoutNanosArg;
    }

    /**
     * The market's jar: the one the launch names, or its release's in the
     * local Maven repository ({@code maven.repo.local}, or {@code
     * ~/.m2/repository}).
     *
     * @param launch how the deployment launches the market
     * @return the path of the market's executable jar, which may not exist
     */
    public static Path jar(final MarketLaunch launch) {
        final Path jar = launch.jar();
        if (jar != null) {
            return jar;
        }
        final String release = Objects.requireNonNull(launch.release(), "release");
        final String local = System.getProperty("maven.repo.local");
        final Path repository = local != null && !local.isBlank()
                ? Path.of(local) : Path.of(System.getProperty("user.home"), ".m2", "repository");
        return repository.resolve(Path.of("com", "soliscode", "market-app", release,
                "market-app-" + release + "-boot.jar"));
    }

    /**
     * Start the market and wait until it is ready.
     *
     * @param launch        how to start it
     * @param configuration its configuration file's text, giving each
     *                      port as a number or as 0 for the market to
     *                      choose
     * @param runDirectory  the run's directory, which exists
     * @param abandon       checked while waiting: when it says so, the
     *                      start is abandoned and the market stopped
     * @throws MarketProcessException if it cannot be started, exits, or
     *                                is not ready within the launch's
     *                                ready timeout, or its readiness file
     *                                does not give the ports it bound; it
     *                                is not left running
     * @return the running market, ready, with the ports it bound
     */
    public static MarketProcess start(final MarketLaunch launch, final String configuration,
                                      final Path runDirectory, final BooleanSupplier abandon) {
        return start(launch, configuration, runDirectory, false, abandon);
    }

    /**
     * Start the market and wait until it is ready, with its binary order entry on or off (T-0138).
     *
     * @param launch           how to start it
     * @param configuration    its configuration file's text
     * @param runDirectory     the run's directory, which exists
     * @param binaryOrderEntry whether the configuration switches binary order entry on: then the
     *                         readiness file must give {@code fixp-port}
     * @param abandon          checked while waiting: when it says so, the start is abandoned
     * @throws MarketProcessException as {@link #start(MarketLaunch, String, Path, BooleanSupplier)} does, and
     *                                if binary order entry is on and the readiness file gives no port for it
     * @return the running market, ready, with the ports it bound
     */
    public static MarketProcess start(final MarketLaunch launch, final String configuration,
                                      final Path runDirectory, final boolean binaryOrderEntry,
                                      final BooleanSupplier abandon) {
        final Path jar = jar(launch);
        if (!Files.isRegularFile(jar)) {
            throw new MarketProcessException("the market's jar " + jar + " does not exist"
                    + (launch.release() == null ? "" : "; install the market's release " + launch.release()
                    + " (com.soliscode:market-app:" + launch.release() + ":jar:boot)"), List.of());
        }
        final Path venue = runDirectory.resolve(VENUE);
        final Path configurationFile = runDirectory.resolve(CONFIGURATION);
        final Path log = runDirectory.resolve(LOG);
        try {
            // A market killed from outside cannot remove its working files (market release 1.0.7).
            deleteTree(venue);
            Files.createDirectories(venue);
            Files.writeString(configurationFile, configuration, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new MarketProcessException("cannot prepare " + runDirectory + ": " + e.getMessage(), List.of());
        }
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(JVM_FLAGS);
        command.add("-Xmx" + launch.heap());
        command.add("-jar");
        command.add(jar.toAbsolutePath().toString());
        command.add("--spring.config.additional-location=file:" + configurationFile.toAbsolutePath());
        final Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(runDirectory.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
            Files.writeString(runDirectory.resolve(PID), process.pid() + System.lineSeparator(),
                    StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new MarketProcessException("cannot start the market from " + jar + ": " + e.getMessage(),
                    tail(log));
        }
        LOGGER.info("Market started from {}, process {}; waiting up to {} s for it to be ready", jar, process.pid(),
                TimeUnit.NANOSECONDS.toSeconds(launch.readyTimeoutNanos()));
        final MarketConfiguration.Ports ports;
        try {
            ports = awaitReady(process, runDirectory, launch.readyTimeoutNanos(), binaryOrderEntry, abandon);
        } catch (final RuntimeException e) {
            stop(process, launch.stopTimeoutNanos());
            throw e;
        }
        LOGGER.info("Market ready: order entry on {}, market data on {}{}", ports.orderEntry(), ports.marketData(),
                ports.fixp() == 0 ? "" : ", binary order entry on " + ports.fixp());
        return new MarketProcess(process, runDirectory, ports, launch.stopTimeoutNanos());
    }

    /**
     * The configuration's readiness file, for {@link MarketConfiguration#write}.
     *
     * @param runDirectory the run's directory
     * @return the absolute path the market writes its readiness file to
     */
    public static Path readinessFile(final Path runDirectory) {
        return runDirectory.toAbsolutePath().resolve(VENUE).resolve("market.ready");
    }

    /**
     * The configuration's working directory, for {@link MarketConfiguration#write}.
     *
     * @param runDirectory the run's directory
     * @return the absolute path of the market's working directory
     */
    public static Path workDirectory(final Path runDirectory) {
        return runDirectory.toAbsolutePath().resolve(VENUE).resolve("work");
    }

    private static MarketConfiguration.Ports awaitReady(final Process process, final Path runDirectory,
                                                        final long timeoutNanos, final boolean binaryOrderEntry,
                                                        final BooleanSupplier abandon) {
        final Path readyFile = readinessFile(runDirectory);
        final long deadline = System.nanoTime() + timeoutNanos;
        while (true) {
            final @Nullable Map<String, String> ready = readiness(readyFile);
            if (ready != null) {
                return boundPorts(readyFile, ready, binaryOrderEntry);
            }
            if (!process.isAlive()) {
                throw new MarketProcessException("the market exited with status " + process.exitValue()
                        + " before it was ready", tail(runDirectory.resolve(LOG)));
            }
            if (abandon.getAsBoolean()) {
                throw new MarketProcessException("the run was stopped while the market was starting", List.of());
            }
            if (System.nanoTime() - deadline > 0L) {
                throw new MarketProcessException("the market was not ready within "
                        + TimeUnit.NANOSECONDS.toSeconds(timeoutNanos) + " s", tail(runDirectory.resolve(LOG)));
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new MarketProcessException("interrupted while waiting for the market", List.of());
            }
        }
    }

    /** The readiness file's lines, by key, once it says {@code ready=true}; {@code null} until then. */
    static @Nullable Map<String, String> readiness(final Path readyFile) {
        final List<String> lines;
        try {
            if (!Files.isRegularFile(readyFile)) {
                return null;
            }
            lines = Files.readAllLines(readyFile, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            // Being written: read it again on the next poll.
            return null;
        }
        final Map<String, String> values = new HashMap<>();
        for (final String line : lines) {
            final int equals = line.indexOf('=');
            if (equals > 0) {
                values.put(line.substring(0, equals).trim(), line.substring(equals + 1).trim());
            }
        }
        return "true".equals(values.get("ready")) ? values : null;
    }

    /**
     * The ports the market bound, from its readiness file, read by key:
     * later releases may add lines. Order entry and market data are
     * needed, and binary order entry when it is on (T-0138, release
     * 0.1.34's {@code fixp-port}); drop copy and the HTTP server are 0 if
     * the file does not give them, and binary order entry when it is off.
     *
     * @throws MarketProcessException if a port needed is missing, not a
     *                                port, or 0
     */
    static MarketConfiguration.Ports boundPorts(final Path readyFile, final Map<String, String> ready,
                                                final boolean binaryOrderEntry) {
        return new MarketConfiguration.Ports(port(readyFile, ready, "order-entry-port", true),
                port(readyFile, ready, "market-data-port", true),
                port(readyFile, ready, "drop-copy-port", false),
                port(readyFile, ready, "http-port", false),
                binaryOrderEntry ? port(readyFile, ready, "fixp-port", true) : 0);
    }

    private static int port(final Path readyFile, final Map<String, String> ready, final String key,
                            final boolean needed) {
        final String value = ready.get(key);
        int port = 0;
        if (value != null) {
            try {
                port = Integer.parseInt(value);
            } catch (final NumberFormatException e) {
                port = -1;
            }
        }
        if (port < 0 || port > 65_535 || (needed && port == 0)) {
            throw new MarketProcessException("the market's readiness file " + readyFile
                    + (value == null ? " does not give " + key : " gives " + key + "=" + value)
                    + ", the port it bound", List.of());
        }
        return port;
    }

    /**
     * The market's process id.
     *
     * @return the operating system's id of the market's process
     */
    public long pid() {
        return process.pid();
    }

    /**
     * The ports the market bound, from its readiness file.
     *
     * @return the ports, 0 for drop copy or HTTP if the file did not give them
     */
    public MarketConfiguration.Ports ports() {
        return ports;
    }

    /**
     * Whether the market process is still running.
     *
     * @return true while the process has not exited
     */
    public boolean isAlive() {
        return process.isAlive();
    }

    /**
     * Run {@code action} if the market exits before it is asked to stop:
     * a market that dies during a run. Runs on a thread of the JVM's.
     *
     * @param action what to do when the market exits unasked
     */
    public void onUnexpectedExit(final Runnable action) {
        // Deliberately not kept, as before: nothing waits on the action, which records the exit itself.
        final CompletableFuture<Void> _ = process.onExit().thenRun(() -> {
            if (!stopping) {
                action.run();
            }
        });
    }

    /**
     * The status the market exited with.
     *
     * @return the exit status, or {@code null} if it is running
     */
    public @Nullable Integer exitStatus() {
        return process.isAlive() ? null : process.exitValue();
    }

    /**
     * The end of the market's log, for a failure to show.
     *
     * @return at most {@value #LOG_TAIL_LINES} lines, in the order written; none if it cannot be read
     */
    public List<String> logTail() {
        return tail(runDirectory.resolve(LOG));
    }

    /**
     * Stop the market and wait for it to exit: {@code SIGTERM}, then,
     * after the stop timeout, {@code SIGKILL}. Its children, if it has
     * any, are killed with it.
     */
    @Override
    public void close() {
        stopping = true;
        stop(process, stopTimeoutNanos);
    }

    private static void stop(final Process process, final long stopTimeoutNanos) {
        if (!process.isAlive()) {
            return;
        }
        LOGGER.info("Stopping the market, process {}", process.pid());
        final List<ProcessHandle> children = process.descendants().toList();
        process.destroy();
        try {
            if (!process.waitFor(stopTimeoutNanos, TimeUnit.NANOSECONDS)) {
                LOGGER.warn("The market had not exited {} s after it was asked to; killing it",
                        TimeUnit.NANOSECONDS.toSeconds(stopTimeoutNanos));
                process.destroyForcibly();
                process.waitFor();
            }
        } catch (final InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
        children.forEach(ProcessHandle::destroyForcibly);
        LOGGER.info("Market stopped, status {}", process.isAlive() ? "unknown" : process.exitValue());
    }

    /** The last lines of a log file, or none if it cannot be read. */
    static List<String> tail(final Path log) {
        final Deque<String> last = new ArrayDeque<>();
        try (Stream<String> lines = Files.lines(log, StandardCharsets.UTF_8)) {
            lines.forEach(line -> {
                last.addLast(line);
                if (last.size() > LOG_TAIL_LINES) {
                    last.removeFirst();
                }
            });
        } catch (final IOException | UncheckedIOException e) {
            return List.of();
        }
        return List.copyOf(last);
    }

    private static void deleteTree(final Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
