package io.github.sukhmanaulakh18.streamcore.lab;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The facts about the machine and software that a result depends on, measured, not assumed. */
final class EnvironmentInfo {
    private EnvironmentInfo() {}

    static Map<String, Object> collect(String brokerInfo, String postgresVersion, String toxiproxyVersion) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        m.put("arch", System.getProperty("os.arch"));
        m.put("cpuModel", cpuModel());
        m.put("cpuCores", Runtime.getRuntime().availableProcessors());
        long mem = -1;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            mem = os.getTotalMemorySize();
        }
        m.put("memoryBytes", mem);
        m.put("jvm", System.getProperty("java.vm.vendor") + " " + System.getProperty("java.vm.name") + " "
                + System.getProperty("java.runtime.version"));
        List<String> flags = ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> a.startsWith("-X")).toList();
        m.put("jvmFlags", flags);
        m.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        m.put("kafkaClientVersion", kafkaClientVersion());
        m.put("kafkaBroker", brokerInfo);
        m.put("postgres", postgresVersion);
        m.put("toxiproxy", toxiproxyVersion);
        return m;
    }

    private static String kafkaClientVersion() {
        try (var in = org.apache.kafka.clients.admin.Admin.class.getResourceAsStream("/kafka/kafka-version.properties")) {
            if (in != null) {
                var p = new java.util.Properties();
                p.load(in);
                return p.getProperty("version", "unknown");
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "unknown";
    }

    private static String cpuModel() {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
                if (line.startsWith("model name")) {
                    return line.substring(line.indexOf(':') + 1).strip();
                }
            }
        } catch (Exception ignored) {
            // not Linux
        }
        return "unknown";
    }
}
