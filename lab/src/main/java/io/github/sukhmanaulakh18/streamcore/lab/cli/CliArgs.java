package io.github.sukhmanaulakh18.streamcore.lab.cli;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Hand-rolled parsing of the {@code streamcore-lab} command line. Passwords are never taken from argv. */
public record CliArgs(String command, String experiment, String bootstrap, String jdbcUrl, String jdbcUser,
        String jdbcPasswordEnv, String toxiproxyApi, int toxiproxyListenPort, String toxiproxyClientHost,
        int toxiproxyClientPort, String toxiproxyUpstreamHost, String kafkaPropertiesFile, List<String> bugs,
        Map<String, String> settings, String out, Duration olderThan, boolean dryRun) {

    /** Thrown for a command line that cannot be used; the message is printed with the usage text. */
    public static final class UsageException extends RuntimeException {
        public UsageException(String message) {
            super(message);
        }
    }

    public static CliArgs parse(String[] args) {
        if (args.length == 0) {
            throw new UsageException("Missing command");
        }
        String command = args[0];
        if (!List.of("list", "run", "cleanup").contains(command)) {
            throw new UsageException("Unknown command '" + command + "'");
        }
        int i = 1;
        String experiment = null;
        if (command.equals("run")) {
            if (args.length < 2 || args[1].startsWith("--")) {
                throw new UsageException("run needs an experiment id");
            }
            experiment = args[1];
            i = 2;
        }
        String bootstrap = null;
        String jdbcUrl = null;
        String jdbcUser = null;
        String passwordEnv = null;
        String toxi = null;
        int listen = 8666;
        Integer clientPort = null;
        String clientHost = "127.0.0.1";
        String upstreamHost = "host.docker.internal";
        String kafkaProps = null;
        List<String> bugs = new ArrayList<>();
        Map<String, String> settings = new LinkedHashMap<>();
        String out = null;
        Duration olderThan = null;
        boolean dryRun = false;
        for (; i < args.length; i++) {
            String a = args[i];
            if (a.equals("--jdbc-password") || a.startsWith("--jdbc-password=")) {
                throw new UsageException("Passwords are not accepted on the command line. Put the password in an "
                        + "environment variable and pass its name with --jdbc-password-env NAME.");
            }
            if (a.equals("--dry-run")) {
                dryRun = true;
                continue;
            }
            if (!a.startsWith("--")) {
                throw new UsageException("Unexpected argument '" + a + "'");
            }
            String name = a;
            String value;
            int eq = a.indexOf('=');
            if (eq > 0) {
                name = a.substring(0, eq);
                value = a.substring(eq + 1);
            } else {
                if (i + 1 >= args.length) {
                    throw new UsageException("Option " + a + " needs a value");
                }
                value = args[++i];
            }
            switch (name) {
                case "--bootstrap" -> bootstrap = value;
                case "--jdbc-url" -> jdbcUrl = value;
                case "--jdbc-user" -> jdbcUser = value;
                case "--jdbc-password-env" -> passwordEnv = value;
                case "--toxiproxy" -> toxi = value;
                case "--toxiproxy-listen-port" -> listen = port(value, name);
                case "--toxiproxy-client-port" -> clientPort = port(value, name);
                case "--toxiproxy-client-host" -> clientHost = value;
                case "--toxiproxy-upstream-host" -> upstreamHost = value;
                case "--kafka-properties" -> kafkaProps = value;
                case "--bug" -> bugs.add(value);
                case "--out" -> out = value;
                case "--older-than" -> olderThan = duration(value);
                case "--set" -> {
                    int e = value.indexOf('=');
                    if (e <= 0) {
                        throw new UsageException("--set needs key=value, got '" + value + "'");
                    }
                    settings.put(value.substring(0, e), value.substring(e + 1));
                }
                default -> throw new UsageException("Unknown option " + name);
            }
        }
        if (!command.equals("list")) {
            require(bootstrap, "--bootstrap");
            require(jdbcUrl, "--jdbc-url");
            require(jdbcUser, "--jdbc-user");
            require(passwordEnv, "--jdbc-password-env");
        }
        if (command.equals("cleanup") && olderThan == null) {
            throw new UsageException("cleanup needs --older-than (for example 1h; 0 removes every lab leftover)");
        }
        return new CliArgs(command, experiment, bootstrap, jdbcUrl, jdbcUser, passwordEnv, toxi, listen, clientHost,
                clientPort == null ? listen : clientPort, upstreamHost, kafkaProps, List.copyOf(bugs), settings, out,
                olderThan, dryRun);
    }

    private static void require(String v, String name) {
        if (v == null || v.isBlank()) {
            throw new UsageException("Missing " + name);
        }
    }

    private static int port(String v, String name) {
        try {
            int p = Integer.parseInt(v);
            if (p < 1 || p > 65535) {
                throw new NumberFormatException();
            }
            return p;
        } catch (NumberFormatException e) {
            throw new UsageException(name + " must be a port number");
        }
    }

    /** {@code 0}, {@code 30s}, {@code 15m}, {@code 2h} or {@code 1d}. */
    static Duration duration(String v) {
        if (v.equals("0")) {
            return Duration.ZERO;
        }
        if (v.length() < 2) {
            throw new UsageException("Bad duration '" + v + "', use 30s, 15m, 2h or 1d");
        }
        try {
            long n = Long.parseLong(v.substring(0, v.length() - 1));
            return switch (v.charAt(v.length() - 1)) {
                case 's' -> Duration.ofSeconds(n);
                case 'm' -> Duration.ofMinutes(n);
                case 'h' -> Duration.ofHours(n);
                case 'd' -> Duration.ofDays(n);
                default -> throw new UsageException("Bad duration '" + v + "', use 30s, 15m, 2h or 1d");
            };
        } catch (NumberFormatException e) {
            throw new UsageException("Bad duration '" + v + "', use 30s, 15m, 2h or 1d");
        }
    }
}
