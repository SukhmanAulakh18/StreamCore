package io.github.sukhmanaulakh18.streamcore.cli;

import io.github.sukhmanaulakh18.streamcore.client.StreamcoreApiException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.Map;
import picocli.CommandLine;

/** Runs one {@code streamcore} command and turns failures into exit codes (documented in docs/cli/README.md). */
public final class Cli {

    static final int EXIT_OK = 0;
    static final int EXIT_API = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_AUTH = 3;

    private Cli() {}

    public static int run(String[] args, Map<String, String> env, Path home, PrintWriter out, PrintWriter err) {
        // Before any parsing, so that no parser message can repeat the value.
        for (String arg : args) {
            if (arg.equals("--token") || arg.startsWith("--token=") || arg.contains("sct_")) {
                err.println("A token is never accepted as an argument: it would stay in your shell history and be visible"
                        + " to other processes. Set STREAMCORE_TOKEN or use --token-file. If you just typed a real token,"
                        + " revoke it and create a new one.");
                return EXIT_USAGE;
            }
        }
        CommandLine command = new CommandLine(new Commands.Root(new Settings(env, home)))
                .setExpandAtFiles(false)
                .setOut(out)
                .setErr(err)
                .setCaseInsensitiveEnumValuesAllowed(true)
                .setExecutionExceptionHandler((e, line, parsed) -> {
                    switch (e) {
                        case CliException failure -> {
                            line.getErr().println(Table.clean(failure.getMessage()));
                            return failure.exitCode();
                        }
                        case StreamcoreApiException api -> {
                            line.getErr().println("Error" + (api.status() == 0 ? "" : " " + api.status()) + ": "
                                    + Table.clean(api.getMessage()));
                            return api.status() == 401 || api.status() == 403 ? EXIT_AUTH : EXIT_API;
                        }
                        case IllegalArgumentException usage -> {
                            line.getErr().println(Table.clean(String.valueOf(usage.getMessage())));
                            return EXIT_USAGE;
                        }
                        default -> {
                            line.getErr().println("Unexpected error: " + e.getClass().getSimpleName());
                            return EXIT_API;
                        }
                    }
                });
        return command.execute(args);
    }
}
