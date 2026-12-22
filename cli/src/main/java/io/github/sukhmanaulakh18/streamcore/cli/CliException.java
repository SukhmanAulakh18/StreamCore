package io.github.sukhmanaulakh18.streamcore.cli;

/** A failure with the exit code it maps to. */
final class CliException extends RuntimeException {

    private final int exitCode;

    private CliException(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
    }

    static CliException failed(String message) {
        return new CliException(Cli.EXIT_API, message);
    }

    static CliException usage(String message) {
        return new CliException(Cli.EXIT_USAGE, message);
    }

    static CliException auth(String message) {
        return new CliException(Cli.EXIT_AUTH, message);
    }

    int exitCode() {
        return exitCode;
    }
}
