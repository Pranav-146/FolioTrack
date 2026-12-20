package com.foliotrack.integration;

import com.foliotrack.FolioTrackApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Arrays;
import java.util.Map;

// Starts the real application outside the Spring test framework: for tests that need to boot it against a
// database they prepared first (the upgrade path), or to prove it refuses to start (the role guard).
final class ApplicationLauncher {

    private ApplicationLauncher() {
    }

    // Passed as command-line arguments, which outrank application.yml. (SpringApplicationBuilder.properties() would
    // set DEFAULT properties, the lowest precedence, so application.yml's localhost URL would win.)
    static ConfigurableApplicationContext start(Map<String, String> properties) {
        String[] args = properties.entrySet().stream()
                .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                .toArray(String[]::new);
        return new SpringApplicationBuilder(FolioTrackApplication.class)
                .run(append(args, "--server.port=0"));
    }

    private static String[] append(String[] args, String arg) {
        String[] all = Arrays.copyOf(args, args.length + 1);
        all[args.length] = arg;
        return all;
    }

    static int port(ConfigurableApplicationContext context) {
        return Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
    }
}
