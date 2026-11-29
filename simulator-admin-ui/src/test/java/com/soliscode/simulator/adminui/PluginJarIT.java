/*
 * Copyright 2026 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.simulator.adminui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.soliscode.webui.plugin.host.discovery.DiscoveredPlugin;
import com.soliscode.webui.plugin.host.discovery.PluginDiscovery;
import com.soliscode.webui.plugin.host.discovery.PluginRegistry;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The shaded {@code -plugin} jar meets the framework's load-time contract
 * (T-0065): the host's real discovery finds both plugins in it, each in an
 * isolated class loader, which checks the manifest's SPI versions against
 * the descriptors, the service entries, and the public constructors; and
 * the jar does not bundle the SPI or any simulator class, nor the action
 * service file of the SPI before 1.0.
 */
final class PluginJarIT {

    @Test
    void theHostShouldDiscoverBothPlugins(@TempDir final Path plugins) throws IOException {
        Files.copy(shadedJar(), plugins.resolve("simulator-admin-ui.jar"), StandardCopyOption.REPLACE_EXISTING);

        final PluginRegistry registry = PluginDiscovery.discover(plugins);

        final DiscoveredPlugin data = registry.find(SimulatorDataSourcePlugin.PLUGIN_ID).orElseThrow(
                () -> new AssertionError("the host did not discover " + SimulatorDataSourcePlugin.PLUGIN_ID));
        assertThat(data.servesData()).isTrue();
        assertThat(data.asDataSource().descriptor().spiVersion()).isEqualTo(SimulatorDataSourcePlugin.SPI_VERSION);
        assertThat(data.pluginClass().getClassLoader()).isNotSameAs(getClass().getClassLoader());
        final DiscoveredPlugin actions = registry.find(SimulatorCommandPlugin.PLUGIN_ID).orElseThrow(
                () -> new AssertionError("the host did not discover " + SimulatorCommandPlugin.PLUGIN_ID));
        assertThat(actions.servesActions()).isTrue();
        assertThat(actions.asAction().descriptor().actionSpiVersion())
                .isEqualTo(SimulatorCommandPlugin.ACTION_SPI_VERSION);
        assertThat(actions.pluginClass().getClassLoader()).isNotSameAs(getClass().getClassLoader());
    }

    @Test
    void theJarShouldBundleNeitherTheSpiNorTheSimulator() throws IOException {
        try (JarFile jar = new JarFile(shadedJar().toFile())) {
            assertThat(jar.stream().map(entry -> entry.getName())
                    .filter(name -> name.endsWith(".class"))
                    .filter(name -> name.startsWith("com/soliscode/webui/datasource/spi/")
                            || name.startsWith("com/soliscode/webui/common/")
                            || name.startsWith("com/soliscode/simulator/") && !name.startsWith(
                                    "com/soliscode/simulator/adminui/"))
                    .toList()).isEmpty();
            assertThat(jar.getEntry("com/fasterxml/jackson/databind/ObjectMapper.class"))
                    .as("Jackson travels with the plugins").isNotNull();
            assertThat(jar.getEntry("META-INF/services/com.soliscode.webui.plugin.spi.ActionPlugin"))
                    .as("the pre-1.0 action service file, which a 1.0 host refuses (T-0135)").isNull();
        }
    }

    private static Path shadedJar() throws IOException {
        try (Stream<Path> jars = Files.list(Path.of("target"))) {
            final List<Path> found = jars.filter(p -> p.getFileName().toString().endsWith("-plugin.jar")).toList();
            assertThat(found).as("one shaded -plugin jar in target/").hasSize(1);
            return found.get(0);
        }
    }
}
