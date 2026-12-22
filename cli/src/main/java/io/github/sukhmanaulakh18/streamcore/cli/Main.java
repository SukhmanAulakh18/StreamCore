package io.github.sukhmanaulakh18.streamcore.cli;

import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.file.Path;

/** Entry point of the {@code streamcore} command. */
public final class Main {

    private Main() {}

    public static void main(String[] args) {
        PrintWriter out = new PrintWriter(System.out, true, Charset.defaultCharset());
        PrintWriter err = new PrintWriter(System.err, true, Charset.defaultCharset());
        System.exit(Cli.run(args, System.getenv(), Path.of(System.getProperty("user.home")), out, err));
    }
}
