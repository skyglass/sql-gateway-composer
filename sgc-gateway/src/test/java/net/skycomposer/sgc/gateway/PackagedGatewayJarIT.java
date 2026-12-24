package net.skycomposer.sgc.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The packaged gateway holds every library its plugins load at run time, which the test class path cannot show: a
 * test-scoped declaration once left the Keycloak plugin's token library out of the jar.
 */
class PackagedGatewayJarIT {

    @Test
    void thePackagedGatewayHoldsTheLibrariesOfTheKeycloakPlugin() throws IOException {
        final List<String> libraries;
        try (JarFile jar = new JarFile(packagedJar().toFile())) {
            libraries = jar.stream().map(JarEntry::getName).filter(name -> name.startsWith("BOOT-INF/lib/")).toList();
        }
        assertThat(libraries).anyMatch(name -> name.startsWith("BOOT-INF/lib/sgc-identity-keycloak-"))
                .anyMatch(name -> name.startsWith("BOOT-INF/lib/nimbus-jose-jwt-"));
    }

    private static Path packagedJar() throws IOException {
        try (Stream<Path> files = Files.list(Path.of("target"))) {
            return files.filter(file -> file.getFileName().toString().matches("sgc-gateway-[^-]+(-SNAPSHOT)?\\.jar"))
                    .findFirst().orElseThrow(() -> new IllegalStateException("no packaged gateway jar in target"));
        }
    }
}
