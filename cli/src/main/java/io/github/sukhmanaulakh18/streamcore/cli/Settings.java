package io.github.sukhmanaulakh18.streamcore.cli;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Properties;

/**
 * Where the server URL and the token come from: a flag, then the environment, then
 * {@code ~/.config/streamcore/config}. The token is read from the environment or a file, never from an argument.
 */
record Settings(Map<String, String> env, Path home) {

    private static final int MAX_TOKEN_FILE = 4096;

    /** Under {@code $XDG_CONFIG_HOME}, else {@code $HOME/.config}, else the Java user home. */
    Path configFile() {
        Path base = absolute(env.get("XDG_CONFIG_HOME"));
        if (base == null) {
            Path userHome = absolute(env.get("HOME"));
            base = (userHome != null ? userHome : home).resolve(".config");
        }
        return base.resolve("streamcore").resolve("config");
    }

    /** A relative or empty value is ignored, as the XDG base directory specification asks. */
    private static Path absolute(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Path path = Path.of(value);
        return path.isAbsolute() ? path : null;
    }

    private Properties config() {
        Properties p = new Properties();
        try {
            p.load(new StringReader(Files.readString(configFile(), StandardCharsets.UTF_8)));
        } catch (NoSuchFileException e) {
            return p;
        } catch (IOException | IllegalArgumentException e) {
            throw CliException.usage("Cannot read " + configFile() + ".");
        }
        return p;
    }

    String url(String flag) {
        String url = first(flag, env.get("STREAMCORE_URL"), config().getProperty("url"));
        if (url == null) {
            throw CliException.usage("No server URL. Use --url, STREAMCORE_URL or 'streamcore login'.");
        }
        return url;
    }

    String token(Path tokenFileFlag) {
        if (tokenFileFlag != null) {
            return readToken(tokenFileFlag);
        }
        String fromEnv = first(env.get("STREAMCORE_TOKEN"));
        if (fromEnv != null) {
            return fromEnv;
        }
        String file = first(config().getProperty("token-file"));
        if (file == null) {
            throw CliException.auth("No access token. Set STREAMCORE_TOKEN, use --token-file or 'streamcore login'.");
        }
        return readToken(Path.of(file));
    }

    static String readToken(Path file) {
        try {
            if (Files.size(file) > MAX_TOKEN_FILE) {
                throw CliException.auth("The token file " + file + " is too large to be a token file.");
            }
            String token = Files.readString(file, StandardCharsets.UTF_8).strip();
            if (token.isEmpty()) {
                throw CliException.auth("The token file " + file + " is empty.");
            }
            return token;
        } catch (IOException e) {
            throw CliException.auth("Cannot read the token file " + file + ".");
        }
    }

    /** Writes the config file readable by its owner only, replacing it in one step. The token itself is not copied. */
    Path save(String url, Path tokenFile) {
        Path file = configFile();
        try {
            boolean posix = file.getFileSystem().supportedFileAttributeViews().contains("posix");
            Files.createDirectories(file.getParent());
            Path temp = posix
                    ? Files.createTempFile(file.getParent(), "config", ".tmp",
                            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                    : Files.createTempFile(file.getParent(), "config", ".tmp");
            Files.writeString(temp, "url=" + escape(url) + "\ntoken-file=" + escape(tokenFile.toAbsolutePath().toString()) + "\n",
                    StandardCharsets.UTF_8);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return file;
        } catch (IOException e) {
            throw CliException.usage("Cannot write " + file + ".");
        }
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r");
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return null;
    }
}
