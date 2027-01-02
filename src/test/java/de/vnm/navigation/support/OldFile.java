package de.vnm.navigation.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

/** A SQLite file as the version before meta#576 left it, from {@code copy/*.sql}. */
public final class OldFile {

    private OldFile() {
    }

    /** The old schema with the rows of {@code copy/old-data.sql}. */
    public static Path create() {
        Path file = empty();
        run(file, script("old-schema.sql").replaceAll("(?m)--.*$", "").split(";"));
        run(file, script("old-data.sql").lines().filter(line -> line.startsWith("INSERT")).toArray(String[]::new));
        return file;
    }

    public static Path empty() {
        try {
            Path directory = Files.createTempDirectory("navigation-old-file");
            directory.toFile().deleteOnExit();
            Path file = directory.resolve("nav.db");
            file.toFile().deleteOnExit();
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static void run(Path file, String... statements) {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                if (!sql.replaceAll("(?m)^--.*$", "").isBlank()) {
                    statement.execute(sql);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String script(String name) {
        try (var in = OldFile.class.getResourceAsStream("/copy/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
