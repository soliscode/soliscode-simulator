/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import java.net.URL;

import org.jspecify.annotations.Nullable;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.core.joran.spi.JoranException;

/**
 * The command-line tool's logging (T-0060, F-008): log lines to standard
 * error, so that standard output holds only what a command prints. The
 * configuration is the resource {@value #CONFIGURATION}; what it says,
 * and how to raise the levels without rebuilding, is written there.
 *
 * <p>Applied by {@link SimulatorMain#main} and nowhere else: a caller of
 * {@link SimulatorCli#execute}, such as a test with the market embedded
 * beside it, keeps the logging it has.
 */
final class CliLogging {

    /** The configuration, beside this class; a name Logback does not look for on its own. */
    static final String CONFIGURATION = "logging.xml";
    /** Set to a Logback configuration file to use it in place of the tool's own. */
    static final String OWN_CONFIGURATION = "logback.configurationFile";
    /** Spring Boot leaves logging as it finds it when this names {@code none}. */
    private static final String SPRING_LOGGING_SYSTEM = "org.springframework.boot.logging.LoggingSystem";

    private CliLogging() { }

    /**
     * Configure logging for a command run from the command line. Does
     * nothing if a configuration file of the user's own is named, or if
     * the logging backend is not Logback.
     */
    static void configure() {
        // serve starts a Spring Boot application, which would otherwise reconfigure logging to standard output.
        if (System.getProperty(SPRING_LOGGING_SYSTEM) == null) {
            System.setProperty(SPRING_LOGGING_SYSTEM, "none");
        }
        if (System.getProperty(OWN_CONFIGURATION) != null) {
            return;
        }
        final ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        final @Nullable URL configuration = CliLogging.class.getResource(CONFIGURATION);
        if (!(factory instanceof LoggerContext context) || configuration == null) {
            return;
        }
        context.reset();
        final JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        try {
            configurator.doConfigure(configuration);
        } catch (final JoranException e) {
            // Logback has already reported the problem through its own status listener.
            context.reset();
        }
    }
}
