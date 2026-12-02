package com.nextturn.infrastructure.migration;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.UnaryOperator;

/**
 * Resolves datasource and migration options for the one-shot migration CLI
 * ({@code --nextturn.migration-only=true}) without booting the Spring context.
 * <p>
 * Resolution precedence (highest first): command-line arguments, JVM system properties,
 * operating-system environment variables, {@code .env} files, then built-in defaults.
 */
public record MigrationSettings(
        String datasourceUrl,
        String username,
        String password,
        boolean includeCentral,
        boolean includeTenants,
        String centralLocations,
        String tenantLocations,
        boolean baselineOnMigrate,
        List<String> tenantFilter
) {

    public static final String MIGRATION_ONLY_FLAG = "nextturn.migration-only";
    public static final String DEFAULT_CENTRAL_LOCATIONS = "classpath:db/migration/central";
    public static final String DEFAULT_TENANT_LOCATIONS = "classpath:db/migration/tenant";
    public static final String DEFAULT_USERNAME = "nextturn";

    /**
     * Returns {@code true} when the process was launched in one-shot migration mode, either via
     * {@code --nextturn.migration-only[=true]}, the {@link #MIGRATION_ONLY_FLAG} system property,
     * or the {@code NEXTTURN_MIGRATION_ONLY} environment variable.
     */
    public static boolean isMigrationOnly(String[] args) {
        String argValue = extractArg(args, MIGRATION_ONLY_FLAG);
        if (argValue != null) {
            return parseBoolean(argValue, true);
        }
        String sysProp = System.getProperty(MIGRATION_ONLY_FLAG);
        if (sysProp != null) {
            return parseBoolean(sysProp, true);
        }
        String env = System.getenv(toEnvName(MIGRATION_ONLY_FLAG));
        return env != null && parseBoolean(env, true);
    }

    public static MigrationSettings resolve(String[] args) {
        return resolve(args, loadEnvFiles(), System::getProperty, System::getenv);
    }

    static MigrationSettings resolve(
            String[] args,
            Properties envFile,
            UnaryOperator<String> systemProperty,
            UnaryOperator<String> environment
    ) {
        Map<String, String> cliArgs = parseArgs(args);

        String url = lookup(cliArgs, "spring.datasource.url", envFile, systemProperty, environment);
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(
                    "Missing datasource URL. Provide --spring.datasource.url=... or set SPRING_DATASOURCE_URL."
            );
        }

        String username = firstNonBlank(
                lookup(cliArgs, "spring.datasource.username", envFile, systemProperty, environment),
                DEFAULT_USERNAME
        );
        String password = firstNonBlank(
                lookup(cliArgs, "spring.datasource.password", envFile, systemProperty, environment),
                ""
        );
        boolean includeCentral = parseBoolean(
                lookup(cliArgs, "nextturn.migration.include-central", envFile, systemProperty, environment),
                true
        );
        boolean includeTenants = parseBoolean(
                lookup(cliArgs, "nextturn.migration.include-tenants", envFile, systemProperty, environment),
                true
        );
        String centralLocations = firstNonBlank(
                lookup(cliArgs, "nextturn.migration.central-locations", envFile, systemProperty, environment),
                DEFAULT_CENTRAL_LOCATIONS
        );
        String tenantLocations = firstNonBlank(
                lookup(cliArgs, "nextturn.migration.tenant-locations", envFile, systemProperty, environment),
                DEFAULT_TENANT_LOCATIONS
        );
        boolean baselineOnMigrate = parseBoolean(
                lookup(cliArgs, "nextturn.migration.baseline-on-migrate", envFile, systemProperty, environment),
                true
        );
        List<String> tenantFilter = parseCsv(
                lookup(cliArgs, "nextturn.migration.tenants", envFile, systemProperty, environment)
        );

        return new MigrationSettings(
                url.trim(),
                username.trim(),
                password,
                includeCentral,
                includeTenants,
                centralLocations.trim(),
                tenantLocations.trim(),
                baselineOnMigrate,
                tenantFilter
        );
    }

    private static String lookup(
            Map<String, String> cliArgs,
            String dottedKey,
            Properties envFile,
            UnaryOperator<String> systemProperty,
            UnaryOperator<String> environment
    ) {
        String cli = cliArgs.get(dottedKey);
        if (cli != null) {
            return cli;
        }
        String sys = systemProperty.apply(dottedKey);
        if (sys != null) {
            return sys;
        }
        String envName = toEnvName(dottedKey);
        String env = environment.apply(envName);
        if (env != null) {
            return env;
        }
        if (envFile != null) {
            String fromEnvFile = envFile.getProperty(envName);
            if (fromEnvFile != null) {
                return fromEnvFile;
            }
            return envFile.getProperty(dottedKey);
        }
        return null;
    }

    /**
     * Parses {@code --key=value} pairs (and bare {@code --key} boolean flags) into a map.
     */
    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> parsed = new HashMap<>();
        if (args == null) {
            return parsed;
        }
        for (String raw : args) {
            if (raw == null || !raw.startsWith("--")) {
                continue;
            }
            String token = raw.substring(2);
            int eq = token.indexOf('=');
            if (eq < 0) {
                parsed.put(token, "true");
            } else {
                parsed.put(token.substring(0, eq), token.substring(eq + 1));
            }
        }
        return parsed;
    }

    private static String extractArg(String[] args, String key) {
        Map<String, String> parsed = parseArgs(args);
        return parsed.get(key);
    }

    private static Properties loadEnvFiles() {
        Properties props = new Properties();
        Path workingDir = Path.of(System.getProperty("user.dir", "."));
        // Root env first, then backend-local .env so the most specific file wins.
        for (Path candidate : new Path[]{
                workingDir.resolve("../.env").normalize(),
                workingDir.resolve(".env").normalize()
        }) {
            loadEnvFile(candidate, props);
        }
        return props;
    }

    private static void loadEnvFile(Path path, Properties into) {
        if (path == null || !Files.isRegularFile(path)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            into.load(reader);
        } catch (IOException ignored) {
            // Missing or unreadable optional env file is not fatal for the CLI.
        }
    }

    private static String toEnvName(String dottedKey) {
        return dottedKey.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
    }

    private static boolean parseBoolean(String value, boolean defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "true", "1", "yes", "y", "on" -> true;
            case "false", "0", "no", "n", "off" -> false;
            default -> defaultValue;
        };
    }

    private static List<String> parseCsv(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        for (String part : value.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }

    private static String firstNonBlank(String value, String fallback) {
        return (value != null && !value.isBlank()) ? value : fallback;
    }
}