/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.StopSignal;

/**
 * The simulator's entry point: runs {@link SimulatorCli} on the process's
 * own standard output and standard error, and exits with its status.
 *
 * <p>The two streams are opened on the process's file descriptors and
 * handed to {@link SimulatorCli#execute}, which writes only to the streams
 * it is given (T-0156). Standard output holds only the summary; the log
 * goes to standard error ({@link CliLogging}).
 */
public final class SimulatorMain {

    private static final long SHUTDOWN_WAIT_SECONDS = 150L;

    private SimulatorMain() { }

    /**
     * Run a command and exit with its status. An interrupt or
     * termination signal during {@code run} ends the run in order and
     * still exits with the run's own status.
     *
     * @param args the command line
     */
    public static void main(final String[] args) {
        CliLogging.configure();
        final StopSignal stop = new StopSignal();
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicInteger status = new AtomicInteger(SimulatorCli.EXIT_FAILED);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> awaitOrderlyEnd(stop, finished, status),
                "simulator-shutdown"));
        final PrintStream out = open(FileDescriptor.out);
        final PrintStream err = open(FileDescriptor.err);
        status.set(SimulatorCli.execute(args, out, err, stop, ArtioMarketLink::connect));
        out.flush();
        err.flush();
        finished.countDown();
        System.exit(status.get());
    }

    /** A UTF-8 stream on one of the process's file descriptors, flushed at each line. */
    private static PrintStream open(final FileDescriptor descriptor) {
        return new PrintStream(new FileOutputStream(descriptor), true, StandardCharsets.UTF_8);
    }

    /**
     * On a signal the JVM starts shutting down while the run is still
     * going. Ask the run to stop, wait for it to finish its own
     * shutdown, then end the process with the run's status rather than
     * the signal's.
     */
    private static void awaitOrderlyEnd(final StopSignal stop, final CountDownLatch finished,
                                        final AtomicInteger status) {
        if (finished.getCount() == 0L) {
            return;
        }
        stop.request();
        try {
            if (finished.await(SHUTDOWN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Runtime.getRuntime().halt(status.get());
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
