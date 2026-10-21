package com.soliscode.simulator.app.market;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.PrimitiveIterator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.simulator.config.Deployment.MarketLaunch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * Unit tests for the parts of {@link MarketProcess} that start nothing:
 * finding the jar, choosing ports, and reading the end of the log. Starting
 * and stopping the market is covered by the integration tests ({@code
 * UpCommandTest}).
 */
final class MarketProcessTest {

    private static final long SECOND = 1_000_000_000L;

    @TempDir
    private Path directory;

    @Test
    void aReleaseShouldBeFoundInTheLocalRepository() {
        final MarketLaunch launch = new MarketLaunch(null, "0.1.13", Path.of("market.yaml"), SECOND, SECOND, "1g");
        final String before = System.getProperty("maven.repo.local");
        try {
            System.setProperty("maven.repo.local", directory.toString());
            assertThat(MarketProcess.jar(launch)).isEqualTo(directory.resolve(
                    "com/soliscode/market-app/0.1.13/market-app-0.1.13-boot.jar"));
        } finally {
            if (before == null) {
                System.clearProperty("maven.repo.local");
            } else {
                System.setProperty("maven.repo.local", before);
            }
        }
        final Path jar = Path.of("/opt/market.jar");
        assertThat(MarketProcess.jar(new MarketLaunch(jar, null, Path.of("m.yaml"), SECOND, SECOND, "1g")))
                .isEqualTo(jar);
    }

    @Test
    void aMissingJarShouldBeRefusedBeforeAnythingStarts() {
        final MarketLaunch launch = new MarketLaunch(directory.resolve("none.jar"), null, Path.of("m.yaml"), SECOND,
                SECOND, "1g");

        final MarketProcessException refused = catchThrowableOfType(MarketProcessException.class,
                () -> MarketProcess.start(launch, "", MarketProcess.freePorts(0, 0), directory, () -> false));

        assertThat(refused.getMessage()).startsWith("the market's jar " + directory.resolve("none.jar")
                + " does not exist");
        assertThat(directory.resolve(MarketProcess.PID)).doesNotExist();
    }

    @Test
    void portsShouldBeFourDifferentOnesUnlessGiven() {
        final MarketConfiguration.Ports chosen = MarketProcess.freePorts(0, 0);
        assertThat(IntStream.of(chosen.orderEntry(), chosen.marketData(), chosen.dropCopy(), chosen.web())
                .distinct().count()).isEqualTo(4);
        assertThat(MarketProcess.freePorts(9880, 9881)).satisfies(p -> {
            assertThat(p.orderEntry()).isEqualTo(9880);
            assertThat(p.marketData()).isEqualTo(9881);
        });
    }

    @Test
    void portsShouldBeChosenBelowTheRangesOtherConnectionsAreGiven() {
        final MarketConfiguration.Ports chosen = MarketProcess.freePorts(0, 0);
        assertThat(IntStream.of(chosen.orderEntry(), chosen.marketData(), chosen.dropCopy(), chosen.web()))
                .allSatisfy(port -> assertThat(port).isBetween(MarketProcess.FIRST_PORT, MarketProcess.LAST_PORT));
    }

    @Test
    void aPortHeldOnlyOnTheLoopbackAddressShouldNotBeChosen() throws IOException {
        // Bound, not listening: the market's own bind to every address would succeed beside it, and
        // a connection to 127.0.0.1 would then reach this socket and be refused (T-0070).
        try (ServerSocket held = new ServerSocket()) {
            held.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            final int taken = held.getLocalPort();
            final PrimitiveIterator.OfInt candidates = IntStream.iterate(taken, p -> p + 1).iterator();

            final MarketConfiguration.Ports chosen = MarketProcess.freePorts(0, 0, candidates::nextInt);

            assertThat(IntStream.of(chosen.orderEntry(), chosen.marketData(), chosen.dropCopy(), chosen.web()))
                    .doesNotContain(taken);
        }
    }

    @Test
    void theTailShouldBeTheLastLinesOfTheLog() throws IOException {
        final Path log = directory.resolve(MarketProcess.LOG);
        Files.writeString(log, IntStream.rangeClosed(1, 30).mapToObj(i -> "line " + i)
                .collect(Collectors.joining("\n")));

        assertThat(MarketProcess.tail(log)).hasSize(MarketProcess.LOG_TAIL_LINES)
                .startsWith("line 11").endsWith("line 30");
        assertThat(MarketProcess.tail(directory.resolve("missing.log"))).isEmpty();
    }
}
