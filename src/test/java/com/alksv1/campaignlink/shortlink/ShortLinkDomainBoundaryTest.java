package com.alksv1.campaignlink.shortlink;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 静态源码边界守卫测试：强制保证 {@code shortlink} 与 {@code redirect} 包对
 * {@code campaign}、{@code trackinglink}、{@code stats} 保持零 Java 依赖与零运行时 SQL 耦合。
 */
class ShortLinkDomainBoundaryTest {

    private static final List<String> FORBIDDEN_PACKAGES = List.of(
            "com.alksv1.campaignlink.campaign",
            "com.alksv1.campaignlink.trackinglink",
            "com.alksv1.campaignlink.stats"
    );

    private static final Pattern FORBIDDEN_PACKAGE_PATTERN = Pattern.compile(
            "com\\.alksv1\\.campaignlink\\.(campaign|trackinglink|stats)(?:\\.|;|\\s|$)"
    );

    private static final Pattern FORBIDDEN_SQL_TABLE_PATTERN = Pattern.compile(
            "(?i)\\b(FROM|JOIN|INTO|UPDATE)\\s+`?(campaign|tracking_link|click_event|click_stats_minute|click_batch_dedup)`?\\b"
    );

    @Test
    void shortLinkAndRedirectPackagesHaveZeroForbiddenJavaImportsOrReferences() throws IOException {
        Path projectRoot = Path.of("").toAbsolutePath();
        List<Path> guardedDirs = List.of(
                projectRoot.resolve("src/main/java/com/alksv1/campaignlink/shortlink"),
                projectRoot.resolve("src/main/java/com/alksv1/campaignlink/redirect")
        );

        int scannedFileCount = 0;
        List<String> violations = new ArrayList<>();
        for (Path dir : guardedDirs) {
            assertThat(Files.isDirectory(dir))
                    .as("Expected guarded package directory to exist: %s", dir)
                    .isTrue();
            try (Stream<Path> stream = Files.walk(dir)) {
                List<Path> javaFiles = stream
                        .filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".java"))
                        .sorted()
                        .toList();
                assertThat(javaFiles)
                        .as("Expected Java source files under %s", dir)
                        .isNotEmpty();
                for (Path file : javaFiles) {
                    scannedFileCount++;
                    List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size(); i++) {
                        String line = lines.get(i);
                        if (FORBIDDEN_PACKAGE_PATTERN.matcher(line).find()) {
                            violations.add(projectRoot.relativize(file) + ":" + (i + 1) + " -> " + line.trim());
                        }
                    }
                }
            }
        }

        assertThat(scannedFileCount).isGreaterThan(0);
        assertThat(violations)
                .as("shortlink and redirect packages must not reference %s", FORBIDDEN_PACKAGES)
                .isEmpty();
    }

    @Test
    void shortLinkAndRedirectMappersHaveZeroForbiddenSqlOrPackageReferences() throws IOException {
        Path projectRoot = Path.of("").toAbsolutePath();
        Path shortLinkMapperDir = projectRoot.resolve("src/main/resources/com/alksv1/campaignlink/shortlink");
        Path redirectMapperDir = projectRoot.resolve("src/main/resources/com/alksv1/campaignlink/redirect");

        assertThat(Files.isDirectory(shortLinkMapperDir))
                .as("Expected shortlink mapper directory to exist")
                .isTrue();

        List<Path> xmlFiles = new ArrayList<>();
        for (Path dir : List.of(shortLinkMapperDir, redirectMapperDir)) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> stream = Files.walk(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".xml"))
                        .sorted()
                        .forEach(xmlFiles::add);
            }
        }

        assertThat(xmlFiles).isNotEmpty();
        List<String> violations = new ArrayList<>();
        for (Path xmlFile : xmlFiles) {
            List<String> lines = Files.readAllLines(xmlFile, StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (FORBIDDEN_PACKAGE_PATTERN.matcher(line).find()
                        || FORBIDDEN_SQL_TABLE_PATTERN.matcher(line).find()) {
                    violations.add(projectRoot.relativize(xmlFile) + ":" + (i + 1) + " -> " + line.trim());
                }
            }
        }

        assertThat(violations)
                .as("shortlink and redirect MyBatis mappers must not depend on campaign/tracking_link/stats tables or packages")
                .isEmpty();
    }
}
