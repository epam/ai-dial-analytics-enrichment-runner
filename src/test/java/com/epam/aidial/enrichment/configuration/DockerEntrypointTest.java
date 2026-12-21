package com.epam.aidial.enrichment.configuration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The image's {@code docker-entrypoint.sh}, run as the container runs it, with a {@code java} on the path that prints
 * the arguments it was launched with instead of starting a JVM.
 */
class DockerEntrypointTest {

    private static final String MAX_RAM = "-XX:MaxRAMPercentage=75.0";
    private static final String EXIT_ON_OOM = "-XX:+ExitOnOutOfMemoryError";

    @TempDir
    private Path bin;

    @Test
    void unsetOptionsGetBothDefaultsAheadOfTheJar() throws Exception {
        assertThat(launch(Map.of(), "--server.port=5000"))
                .containsExactly(MAX_RAM, EXIT_ON_OOM, "-jar", "app.jar", "--server.port=5000");
    }

    @Test
    void operatorsHeapSettingWinsInAnyOfTheThreeVariables() throws Exception {
        assertThat(launch(Map.of("JAVA_OPTS", "-Xmx512m"))).containsExactly(EXIT_ON_OOM, "-Xmx512m", "-jar", "app.jar");
        assertThat(launch(Map.of("JAVA_TOOL_OPTIONS", "-XX:MaxRAMPercentage=50"))).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch(Map.of("JDK_JAVA_OPTIONS", "-XX:MaxRAM=2g"))).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch(Map.of("JAVA_OPTS", "-XX:MaxHeapSize=1g"))).doesNotContain(MAX_RAM);
    }

    @Test
    void operatorsExitPolicyWinsAndHeapStillDefaults() throws Exception {
        assertThat(launch(Map.of("JAVA_OPTS", "-XX:+ExitOnOutOfMemoryError")))
                .containsExactly(MAX_RAM, "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar");
        assertThat(launch(Map.of("JAVA_TOOL_OPTIONS", "-XX:+CrashOnOutOfMemoryError"))).containsExactly(MAX_RAM, "-jar", "app.jar");
    }

    /** A heap dump is written before the process exits, so asking for one is no reason to keep running. */
    @Test
    void heapDumpAloneKeepsTheExitDefault() throws Exception {
        assertThat(launch(Map.of("JAVA_OPTS", "-XX:+HeapDumpOnOutOfMemoryError")))
                .containsExactly(MAX_RAM, EXIT_ON_OOM, "-XX:+HeapDumpOnOutOfMemoryError", "-jar", "app.jar");
    }

    @Test
    void debugOptionsStayAheadOfJavaOptions() throws Exception {
        assertThat(launch(Map.of("DEBUG_OPTS", "-agentlib:jdwp=transport=dt_socket", "JAVA_OPTS", "-Xmx1g")))
                .containsExactly(EXIT_ON_OOM, "-agentlib:jdwp=transport=dt_socket", "-Xmx1g", "-jar", "app.jar");
    }

    /** The arguments the script would launch {@code java} with, one per element. */
    private List<String> launch(Map<String, String> env, String... args) throws IOException, InterruptedException {
        Path java = bin.resolve("java");
        if (Files.notExists(java)) {
            Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        List<String> command = new ArrayList<>(List.of("bash", Path.of("docker-entrypoint.sh").toAbsolutePath().toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        Map<String, String> environment = builder.environment();
        environment.keySet().removeAll(List.of("JAVA_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "DEBUG_OPTS"));
        environment.put("PATH", bin + ":" + environment.getOrDefault("PATH", "/usr/bin:/bin"));
        environment.putAll(env);
        Process process = builder.start();
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(output).isZero();
        return output.lines().filter(line -> !line.isBlank()).toList();
    }
}
