/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.cli;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.util.ContextInitializer;
import ch.qos.logback.core.joran.spi.JoranException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The command-line tool's logging (T-0060, F-008): {@link
 * CliLogging#configure} loads the tool's own configuration, at the
 * levels the system properties give, unless the user names a
 * configuration of their own; either way it keeps Spring Boot from
 * taking logging over, unless told otherwise. Each test puts the
 * properties and the logging back as it found them.
 */
final class CliLoggingTest {

    private static final String SPRING_LOGGING_SYSTEM = "org.springframework.boot.logging.LoggingSystem";
    private static final String LEVEL = "simulator.log.level";
    private static final String[] PROPERTIES = {SPRING_LOGGING_SYSTEM, CliLogging.OWN_CONFIGURATION, LEVEL};

    private final @Nullable String[] before = new String[PROPERTIES.length];
    private final LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();

    @BeforeEach
    void keepTheProperties() {
        for (int i = 0; i < PROPERTIES.length; i++) {
            before[i] = System.getProperty(PROPERTIES[i]);
            System.clearProperty(PROPERTIES[i]);
        }
    }

    @AfterEach
    void putThePropertiesAndTheLoggingBack() throws JoranException {
        for (int i = 0; i < PROPERTIES.length; i++) {
            if (before[i] == null) {
                System.clearProperty(PROPERTIES[i]);
            } else {
                System.setProperty(PROPERTIES[i], before[i]);
            }
        }
        context.reset();
        new ContextInitializer(context).autoConfig();
    }

    @Test
    void shouldLoadTheToolsConfigurationAtTheLevelsTheSystemPropertiesGive() {
        System.setProperty(LEVEL, "DEBUG");

        CliLogging.configure();

        assertThat(System.getProperty(SPRING_LOGGING_SYSTEM)).as("Spring Boot leaves logging alone")
                .isEqualTo("none");
        assertThat(context.getLogger("com.soliscode.simulator").getLevel()).isEqualTo(Level.DEBUG);
        final Logger root = context.getLogger(Logger.ROOT_LOGGER_NAME);
        assertThat(root.getLevel()).as("libraries at WARN").isEqualTo(Level.WARN);
        assertThat(root.getAppender("STDERR")).as("to standard error").isNotNull();
    }

    @Test
    void shouldLeaveTheLoggingAloneWhenTheUserNamesTheirOwnConfiguration() {
        System.setProperty(CliLogging.OWN_CONFIGURATION, "my-logback.xml");
        System.setProperty(SPRING_LOGGING_SYSTEM, "org.springframework.boot.logging.logback.LogbackLoggingSystem");
        context.getLogger("com.soliscode.simulator").setLevel(Level.TRACE);

        CliLogging.configure();

        assertThat(System.getProperty(SPRING_LOGGING_SYSTEM)).as("as the user set it")
                .isEqualTo("org.springframework.boot.logging.logback.LogbackLoggingSystem");
        assertThat(context.getLogger("com.soliscode.simulator").getLevel()).as("not reconfigured")
                .isEqualTo(Level.TRACE);
        assertThat(context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STDERR")).isNull();
    }
}
