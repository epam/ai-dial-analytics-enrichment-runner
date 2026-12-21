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
 * the arguments it was launched with instead of starting a JVM, and a fake cgroup hierarchy in place of the
 * container's.
 */
class DockerEntrypointTest {

    private static final String EXIT_ON_OOM = "-XX:+ExitOnOutOfMemoryError";
    private static final String ONE_GIB_HEAP = "-Xmx576m";
    private static final long MIB = 1024L * 1024;
    private static final long GIB = 1024 * MIB;
    /** What cgroup v1 reports for a cgroup with no memory limit. */
    private static final String V1_NO_LIMIT = "9223372036854771712";
    private static final String OPERATOR_LINE = "docker-entrypoint: heap size set by the JVM options; no default added";

    @TempDir
    private Path tmp;

    @Test
    void limitLessTheReserveIsTheHeapAheadOfTheJar() throws Exception {
        Launch launch = launch(cgroupV2(String.valueOf(GIB)), Map.of(), "--server.port=5000");

        assertThat(launch.javaArgs()).containsExactly(ONE_GIB_HEAP, EXIT_ON_OOM, "-jar", "app.jar", "--server.port=5000");
        assertThat(launch.stderr())
                .containsExactly("docker-entrypoint: maximum heap 576 MiB (container memory limit 1024 MiB less a 448 MiB reserve)");
    }

    /** The fixed part covers what follows the classes and threads; the sixteenth covers the collector's own structures. */
    @Test
    void reserveGrowsBySixteenthOfTheLimit() throws Exception {
        Launch launch = launch(cgroupV2(String.valueOf(4 * GIB)), Map.of());

        assertThat(launch.javaArgs()).containsExactly("-Xmx3456m", EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch.stderr())
                .containsExactly("docker-entrypoint: maximum heap 3456 MiB (container memory limit 4096 MiB less a 640 MiB reserve)");
        assertThat(launch(cgroupV2(String.valueOf(8 * GIB)), Map.of()).javaArgs()).containsExactly("-Xmx7296m", EXIT_ON_OOM, "-jar", "app.jar");
    }

    @Test
    void smallLimitKeepsTheJvmDefaultQuarter() throws Exception {
        Launch launch = launch(cgroupV2(String.valueOf(512 * MIB)), Map.of());

        assertThat(launch.javaArgs()).containsExactly("-Xmx128m", EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch.stderr()).containsExactly(
                "docker-entrypoint: maximum heap 128 MiB (a quarter of the container memory limit of 512 MiB, too small to keep a 416 MiB reserve)");
    }

    @Test
    void cgroupV1IsReadWhenV2IsAbsent() throws Exception {
        Path root = cgroup("memory/memory.limit_in_bytes", String.valueOf(2 * GIB));

        assertThat(launch(root, Map.of()).javaArgs()).containsExactly("-Xmx1536m", EXIT_ON_OOM, "-jar", "app.jar");
    }

    @Test
    void noLimitLeavesTheJvmDefault() throws Exception {
        for (Path root : List.of(cgroupV2("max"), cgroup("memory/memory.limit_in_bytes", V1_NO_LIMIT), Files.createTempDirectory(tmp, "cgroup"))) {
            Launch launch = launch(root, Map.of());

            assertThat(launch.javaArgs()).as(root.toString()).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
            assertThat(launch.stderr()).as(root.toString())
                    .containsExactly("docker-entrypoint: no container memory limit under " + root + "; the JVM sizes the heap at its own default");
        }
    }

    @Test
    void operatorsHeapSettingWinsInAnyOfTheThreeVariables() throws Exception {
        Path root = cgroupV2(String.valueOf(GIB));

        Launch launch = launch(root, Map.of("JAVA_OPTS", "-Xmx512m"));
        assertThat(launch.javaArgs()).containsExactly(EXIT_ON_OOM, "-Xmx512m", "-jar", "app.jar");
        assertThat(launch.stderr()).containsExactly(OPERATOR_LINE);
        assertThat(launch(root, Map.of("JAVA_TOOL_OPTIONS", "-XX:MaxRAMPercentage=50")).javaArgs()).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch(root, Map.of("JDK_JAVA_OPTIONS", "-XX:MaxRAM=2g")).javaArgs()).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
        assertThat(launch(root, Map.of("JAVA_OPTS", "-XX:MaxHeapSize=1g")).javaArgs()).containsExactly(EXIT_ON_OOM, "-XX:MaxHeapSize=1g", "-jar", "app.jar");
    }

    /** The JVM refuses an initial heap above an explicit maximum, but raises its own default maximum to meet it. */
    @Test
    void operatorsInitialHeapLeavesTheMaximumToTheJvm() throws Exception {
        Path root = cgroupV2(String.valueOf(GIB));

        Launch launch = launch(root, Map.of("JAVA_OPTS", "-Xms768m"));
        assertThat(launch.javaArgs()).containsExactly(EXIT_ON_OOM, "-Xms768m", "-jar", "app.jar");
        assertThat(launch.stderr()).containsExactly(OPERATOR_LINE);
        assertThat(launch(root, Map.of("JAVA_TOOL_OPTIONS", "-XX:InitialHeapSize=768m")).javaArgs()).containsExactly(EXIT_ON_OOM, "-jar", "app.jar");
    }

    @Test
    void operatorsExitPolicyWinsAndHeapStillDefaults() throws Exception {
        Path root = cgroupV2(String.valueOf(GIB));

        assertThat(launch(root, Map.of("JAVA_OPTS", "-XX:+ExitOnOutOfMemoryError")).javaArgs())
                .containsExactly(ONE_GIB_HEAP, "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar");
        assertThat(launch(root, Map.of("JAVA_TOOL_OPTIONS", "-XX:+CrashOnOutOfMemoryError")).javaArgs()).containsExactly(ONE_GIB_HEAP, "-jar", "app.jar");
    }

    /** A heap dump is written before the process exits, so asking for one is no reason to keep running. */
    @Test
    void heapDumpAloneKeepsTheExitDefault() throws Exception {
        assertThat(launch(cgroupV2(String.valueOf(GIB)), Map.of("JAVA_OPTS", "-XX:+HeapDumpOnOutOfMemoryError")).javaArgs())
                .containsExactly(ONE_GIB_HEAP, EXIT_ON_OOM, "-XX:+HeapDumpOnOutOfMemoryError", "-jar", "app.jar");
    }

    @Test
    void debugOptionsStayAheadOfJavaOptions() throws Exception {
        assertThat(launch(cgroupV2(String.valueOf(GIB)), Map.of("DEBUG_OPTS", "-agentlib:jdwp=transport=dt_socket", "JAVA_OPTS", "-Xmx1g")).javaArgs())
                .containsExactly(EXIT_ON_OOM, "-agentlib:jdwp=transport=dt_socket", "-Xmx1g", "-jar", "app.jar");
    }

    /** A fake cgroup v2 hierarchy whose {@code memory.max} holds {@code value}. */
    private Path cgroupV2(String value) throws IOException {
        return cgroup("memory.max", value);
    }

    /** A fake cgroup hierarchy holding one file, as the kernel writes it: the value and a newline. */
    private Path cgroup(String file, String value) throws IOException {
        Path root = Files.createTempDirectory(tmp, "cgroup");
        Path path = root.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, value + "\n", StandardCharsets.UTF_8);
        return root;
    }

    /** The arguments the script would launch {@code java} with, one per element, and the lines it wrote to standard error. */
    private Launch launch(Path cgroupRoot, Map<String, String> env, String... args) throws IOException, InterruptedException {
        Path bin = tmp.resolve("bin");
        Path java = bin.resolve("java");
        if (Files.notExists(java)) {
            Files.createDirectories(bin);
            Files.writeString(java, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n", StandardCharsets.UTF_8);
            Files.setPosixFilePermissions(java, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        List<String> command = new ArrayList<>(List.of("bash", Path.of("docker-entrypoint.sh").toAbsolutePath().toString()));
        command.addAll(List.of(args));
        Path stderr = Files.createTempFile(tmp, "stderr", ".txt");
        ProcessBuilder builder = new ProcessBuilder(command).redirectError(stderr.toFile());
        Map<String, String> environment = builder.environment();
        environment.keySet().removeAll(List.of("JAVA_OPTS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "DEBUG_OPTS"));
        environment.put("PATH", bin + ":" + environment.getOrDefault("PATH", "/usr/bin:/bin"));
        environment.put("ENTRYPOINT_CGROUP_ROOT", cgroupRoot.toString());
        environment.putAll(env);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        String errors = Files.readString(stderr, StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(output + errors).isZero();
        return new Launch(output.lines().filter(line -> !line.isBlank()).toList(), errors.lines().filter(line -> !line.isBlank()).toList());
    }

    private record Launch(List<String> javaArgs, List<String> stderr) {
    }
}
