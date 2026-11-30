/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.connector;

import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.agrona.concurrent.ManyToOneConcurrentArrayQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One FIXP I/O thread, {@code simulator-fixp-io-<i>} (F-003 design,
 * "Threads and locks"): one selector, the connections handed to it, their
 * timers, and a queue of tasks other threads hand it, each followed by a
 * wake of the selector. A connection's request for {@code OP_WRITE} is
 * not a task but a flag of the connection's, which the loop reads before
 * each select.
 */
final class FixpIoLoop implements AutoCloseable {

    /** The longest a select waits, so that the timers are looked at this often at least. */
    static final long MAX_SELECT_MILLIS = 100L;

    private static final Logger LOG = LoggerFactory.getLogger(FixpIoLoop.class);
    private static final int TASK_CAPACITY = 4_096;
    private static final long JOIN_MILLIS = 2_000L;

    private final Selector selector;
    private final Thread thread;
    private final ManyToOneConcurrentArrayQueue<Runnable> tasks = new ManyToOneConcurrentArrayQueue<>(TASK_CAPACITY);
    private final List<FixpConnection> connections = new ArrayList<>();
    private final Consumer<SelectionKey> onReady = this::onReady;
    private final Consumer<Runnable> runTask = FixpIoLoop::runTask;
    private volatile boolean running = true;

    FixpIoLoop(final int index) throws IOException {
        this.selector = Selector.open();
        this.thread = new Thread(this::run, "simulator-fixp-io-" + index);
        thread.setDaemon(true);
        thread.start();
    }

    /** Hands a task to the loop's thread, and wakes it. A task handed after the loop stopped is dropped. */
    void execute(final Runnable task) {
        while (!tasks.offer(task) && running) {
            Thread.onSpinWait();
        }
        selector.wakeup();
    }

    /** Wakes the loop: a connection asked for its socket's writability. */
    void wakeup() {
        selector.wakeup();
    }

    /** Registers a connection's channel for {@code ops}; on the loop's thread. */
    void register(final FixpConnection connection, final SocketChannel channel, final int ops) throws IOException {
        connection.key(channel.register(selector, ops, connection));
        connections.add(connection);
    }

    /** Stops the thread, after it has closed every connection it holds. */
    @Override
    public void close() {
        running = false;
        selector.wakeup();
        try {
            thread.join(JOIN_MILLIS);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            selector.close();
        } catch (final IOException e) {
            LOG.debug("FIXP I/O selector did not close", e);
        }
    }

    private void run() {
        while (running) {
            try {
                cycle();
            } catch (final IOException | RuntimeException e) {
                LOG.error("FIXP I/O loop {}: an iteration failed; going on", thread.getName(), e);
            }
        }
        tasks.drain(runTask);
        for (final FixpConnection connection : connections) {
            connection.closeChannel();
        }
        connections.clear();
    }

    private void cycle() throws IOException {
        tasks.drain(runTask);
        long timeout = MAX_SELECT_MILLIS;
        final long now = System.nanoTime();
        for (final FixpConnection connection : connections) {
            addWriteInterest(connection);
            final long due = connection.session().nextDeadline(connection, now);
            timeout = Math.min(timeout, TimeUnit.NANOSECONDS.toMillis(Math.max(0L, due - now)));
        }
        final int _ = selector.select(onReady, Math.max(1L, timeout));
        final long after = System.nanoTime();
        for (int i = connections.size() - 1; i >= 0; i--) {
            final FixpConnection connection = connections.get(i);
            if (connection.state() != FixpState.CLOSED) {
                guarded(connection, () -> connection.session().onTick(connection, after));
            }
            if (connection.state() == FixpState.CLOSED) {
                connections.remove(i);
            }
        }
    }

    private static void addWriteInterest(final FixpConnection connection) {
        final SelectionKey key = connection.key();
        if (key != null && key.isValid() && connection.isWriteRequested()) {
            key.interestOps(key.interestOps() | SelectionKey.OP_WRITE);
        }
    }

    private void onReady(final SelectionKey key) {
        final FixpConnection connection = (FixpConnection) key.attachment();
        guarded(connection, () -> ready(connection, key));
    }

    private static void ready(final FixpConnection connection, final SelectionKey key) {
        final FixpSession session = connection.session();
        if (key.isValid() && key.isConnectable()) {
            session.onConnectable(connection);
        }
        if (key.isValid() && key.isReadable()) {
            session.onReadable(connection);
        }
        if (key.isValid() && key.isWritable()) {
            session.onWritable(connection);
        }
    }

    /** Runs a step for one connection; a failure closes that connection, not the loop. */
    private static void guarded(final FixpConnection connection, final Runnable step) {
        try {
            step.run();
        } catch (final RuntimeException e) {
            LOG.error("FIXP session {}: failed on its I/O thread; closing the connection",
                    connection.session().name(), e);
            connection.session().onFailure(connection, e);
        }
    }

    private static void runTask(final Runnable task) {
        try {
            task.run();
        } catch (final RuntimeException e) {
            LOG.error("FIXP I/O task failed", e);
        }
    }
}
