package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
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
 * before it has finished recovering. It is stopped with {@code SIGTERM},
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

    /** The lowest port {@link #freePorts} chooses. */
    static final int FIRST_PORT = 20_000;
    /** The highest port {@link #freePorts} chooses: below Linux's ephemeral range. */
    static final int LAST_PORT = 32_767;

    private static final Logger LOGGER = LoggerFactory.getLogger(MarketProcess.class);
    private static final int PORT_ATTEMPTS = 1_000;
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
     * Four ports nothing holds now: the market binds them a moment later.
     * The market cannot be given 0 and report what it bound (M-12), so
     * the simulator chooses, and there is a moment in which another
     * process can take a port. They are chosen from {@value #FIRST_PORT}
     * to {@value #LAST_PORT}, below the ranges the operating systems hand
     * out for other processes' connections (49152 up on macOS, 32768 up on
     * Linux), so that only a process naming the port itself can (T-0070).
     */
    public static MarketConfiguration.Ports freePorts(final int orderEntry, final int marketData) {
        return freePorts(orderEntry, marketData,
                () -> ThreadLocalRandom.current().nextInt(FIRST_PORT, LAST_PORT + 1));
    }

    /** {@link #freePorts(int, int)}, trying the candidates given. */
    static MarketConfiguration.Ports freePorts(final int orderEntry, final int marketData,
                                               final IntSupplier candidates) {
        final List<ServerSocket> held = new ArrayList<>();
        try {
            return new MarketConfiguration.Ports(
                    orderEntry > 0 ? orderEntry : free(held, candidates),
                    marketData > 0 ? marketData : free(held, candidates),
                    free(held, candidates),
                    free(held, candidates));
        } finally {
            for (final ServerSocket socket : held) {
                try {
                    socket.close();
                } catch (final IOException e) {
                    LOGGER.debug("closing a probe socket", e);
                }
            }
        }
    }

    private static int free(final List<ServerSocket> held, final IntSupplier candidates) {
        @Nullable IOException last = null;
        for (int attempt = 0; attempt < PORT_ATTEMPTS; attempt++) {
            final int port = candidates.getAsInt();
            try {
                // Without SO_REUSEADDR the bind fails if any socket holds the port, one bound to
                // 127.0.0.1 alone included, which the market's own bind would not notice. Held
                // until all are chosen, so the four differ.
                final ServerSocket socket = new ServerSocket();
                socket.setReuseAddress(false);
                try {
                    socket.bind(new InetSocketAddress(port));
                } catch (final IOException e) {
                    socket.close();
                    throw e;
                }
                held.add(socket);
                return port;
            } catch (final IOException e) {
                last = e;
            }
        }
        throw new UncheckedIOException("no free port in " + PORT_ATTEMPTS + " tries",
                Objects.requireNonNull(last, "last"));
    }

    /**
     * Start the market and wait until it is ready.
     *
     * @param launch        how to start it
     * @param configuration its configuration file's text
     * @param ports         the ports the configuration gives it
     * @param runDirectory  the run's directory, which exists
     * @param abandon       checked while waiting: when it says so, the
     *                      start is abandoned and the market stopped
     * @throws MarketProcessException if it cannot be started, exits, or
     *                                is not ready within the launch's
     *                                ready timeout; it is not left running
     */
    public static MarketProcess start(final MarketLaunch launch, final String configuration,
                                      final MarketConfiguration.Ports ports, final Path runDirectory,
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
        final MarketProcess market = new MarketProcess(process, runDirectory, ports, launch.stopTimeoutNanos());
        LOGGER.info("Market started from {}, process {}; waiting up to {} s for it to be ready", jar, process.pid(),
                TimeUnit.NANOSECONDS.toSeconds(launch.readyTimeoutNanos()));
        try {
            market.awaitReady(venue.resolve("market.ready"), launch.readyTimeoutNanos(), abandon);
            return market;
        } catch (final RuntimeException e) {
            market.close();
            throw e;
        }
    }

    /** The configuration's readiness file, for {@link MarketConfiguration#write}. */
    public static Path readinessFile(final Path runDirectory) {
        return runDirectory.toAbsolutePath().resolve(VENUE).resolve("market.ready");
    }

    /** The configuration's working directory, for {@link MarketConfiguration#write}. */
    public static Path workDirectory(final Path runDirectory) {
        return runDirectory.toAbsolutePath().resolve(VENUE).resolve("work");
    }

    private void awaitReady(final Path readyFile, final long timeoutNanos, final BooleanSupplier abandon) {
        final long deadline = System.nanoTime() + timeoutNanos;
        while (true) {
            if (isReady(readyFile)) {
                LOGGER.info("Market ready: order entry on {}, market data on {}", ports.orderEntry(),
                        ports.marketData());
                return;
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

    private static boolean isReady(final Path readyFile) {
        try {
            return Files.isRegularFile(readyFile)
                    && Files.readAllLines(readyFile, StandardCharsets.UTF_8).contains("ready=true");
        } catch (final IOException e) {
            // Being written: read it again on the next poll.
            return false;
        }
    }

    /** The market's process id. */
    public long pid() {
        return process.pid();
    }

    public MarketConfiguration.Ports ports() {
        return ports;
    }

    /** Whether the market process is still running. */
    public boolean isAlive() {
        return process.isAlive();
    }

    /**
     * Run {@code action} if the market exits before it is asked to stop:
     * a market that dies during a run. Runs on a thread of the JVM's.
     */
    public void onUnexpectedExit(final Runnable action) {
        process.onExit().thenRun(() -> {
            if (!stopping) {
                action.run();
            }
        });
    }

    /** The status the market exited with, or {@code null} if it is running. */
    public @Nullable Integer exitStatus() {
        return process.isAlive() ? null : process.exitValue();
    }

    /** The end of the market's log, for a failure to show. */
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
