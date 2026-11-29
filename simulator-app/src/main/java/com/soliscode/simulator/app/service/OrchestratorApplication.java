/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.app.service;

import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

import com.soliscode.simulator.app.ArtioMarketLink;
import com.soliscode.simulator.app.MarketLink;
import com.soliscode.simulator.app.ScenarioRunner;
import com.soliscode.simulator.report.ReportSettings;

/**
 * The orchestrator service (F-010, T-0065): the simulator's first Spring
 * application, holding a {@link RunService} behind {@link
 * OrchestratorController}'s HTTP API, for the admin interface's plugins.
 * It listens on the loopback address only.
 *
 * <p>Started by {@link #start} from the command line's {@code serve}, not
 * by a {@code main} of its own, so that the command line keeps its
 * signal handling and exit status.
 */
@SpringBootApplication
public class OrchestratorApplication {

    /** The port the service listens on when none is given. */
    public static final int DEFAULT_PORT = 8095;

    /** Made by Spring as the application's configuration; {@link #start} is how the service is started. */
    public OrchestratorApplication() {
    }

    /**
     * The service's runs.
     *
     * @param bundles where bundles are found
     * @param runs    where run directories are made
     * @param stepMs  simulated time per pacing step
     */
    @Bean(destroyMethod = "close")
    RunService runService(@Value("${simulator.service.bundles}") final String bundles,
                          @Value("${simulator.service.runs}") final String runs,
                          @Value("${simulator.service.step-ms:50}") final long stepMs,
                          @Value("${simulator.service.report-every-nanos:300000000000}") final long reportEvery,
                          final Function<ArtioMarketLink.Address, MarketLink> markets) {
        return new RunService(Path.of(bundles), Path.of(runs),
                ScenarioRunner.Options.defaults().withStepNanos(stepMs * 1_000_000L)
                        .withReport(ReportSettings.in(Path.of(runs), Map.of()).withIntervalNanos(reportEvery)),
                markets, Clock.system(ZoneId.systemDefault()));
    }

    /**
     * Start the service and return once it is listening. Closing the
     * returned context stops every run, and every market they started.
     *
     * @param port    the port, on 127.0.0.1; 0 for any free port
     * @param bundles where bundles are found
     * @param runs    where run directories are made
     * @param stepMs  simulated time per pacing step
     * @param markets opens the link to a market at an address: {@code
     *                ArtioMarketLink::connect}, or a stand-in in tests
     * @return the service's application context, listening
     */
    public static ConfigurableApplicationContext start(final int port, final Path bundles, final Path runs,
                                                       final long stepMs,
                                                       final Function<ArtioMarketLink.Address, MarketLink> markets) {
        return start(port, bundles, runs, stepMs, ReportSettings.DEFAULT_INTERVAL_NANOS, markets);
    }

    /**
     * As {@link #start(int, Path, Path, long, Function)}, with the
     * interval at which each run writes its report.
     *
     * @param port             the port, on 127.0.0.1; 0 for any free port
     * @param bundles          where bundles are found
     * @param runs             where run directories are made
     * @param stepMs           simulated time per pacing step
     * @param reportEveryNanos how often, in simulated time, each run writes its report
     * @param markets          opens the link to a market at an address
     * @return the service's application context, listening
     */
    public static ConfigurableApplicationContext start(final int port, final Path bundles, final Path runs,
                                                       final long stepMs, final long reportEveryNanos,
                                                       final Function<ArtioMarketLink.Address, MarketLink> markets) {
        Objects.requireNonNull(markets, "markets");
        final SpringApplication application = new SpringApplicationBuilder(OrchestratorApplication.class)
                .web(WebApplicationType.SERVLET)
                .properties(Map.of(
                        "server.address", "127.0.0.1",
                        "server.port", Integer.toString(port),
                        "simulator.service.bundles", bundles.toAbsolutePath().toString(),
                        "simulator.service.runs", runs.toAbsolutePath().toString(),
                        "simulator.service.step-ms", Long.toString(stepMs),
                        "simulator.service.report-every-nanos", Long.toString(reportEveryNanos),
                        "spring.main.banner-mode", "off",
                        "management.endpoints.web.exposure.include", "health"))
                .initializers(context -> context.getBeanFactory().registerSingleton("markets", markets))
                .build();
        application.setRegisterShutdownHook(false);
        return application.run();
    }
}
