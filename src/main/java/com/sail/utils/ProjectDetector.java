package com.sail.utils;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.stream.Stream;

@Component
public class ProjectDetector {

    public enum Framework {
        STATIC("STATIC"),
        SPRINGBOOT_MAVEN("SPRINGBOOT_MAVEN"),
        SPRINGBOOT_GRADLE("SPRINGBOOT_GRADLE"),
        NODEJS("NODEJS"),
        PYTHON("PYTHON"),
        GOLANG("GOLANG"),
        UNKNOWN("UNKNOWN");

        private final String value;
        Framework(String value) { this.value = value; }
        public String getValue() { return value; }
    }

    public enum BuildTool {
        MAVEN, GRADLE, NPM, YARN, PNPM, PIP, POETRY, GO_MODULES, NONE
    }

    public static class DetectionResult {
        private final Framework framework;
        private final BuildTool buildTool;
        private final String rootFolder;
        private final Map<String, Object> metadata;
        private final List<DeploymentWarning> warnings;

        public DetectionResult(Framework framework, BuildTool buildTool, String rootFolder, Map<String, Object> metadata, List<DeploymentWarning> warnings) {
            this.framework = framework;
            this.buildTool = buildTool;
            this.rootFolder = rootFolder;
            this.metadata = metadata;
            this.warnings = warnings;
        }

        public Framework getFramework() { return framework; }
        public BuildTool getBuildTool() { return buildTool; }
        public String getRootFolder() { return rootFolder; }
        public Map<String, Object> getMetadata() { return metadata; }
        public List<DeploymentWarning> getWarnings() { return warnings; }
    }

    public static class DeploymentWarning {
        private final String code;
        private final String severity;
        private final String message;
        private final String fixHint;
        private final String configKey;

        public DeploymentWarning(String code, String severity, String message, String fixHint, String configKey) {
            this.code = code;
            this.severity = severity;
            this.message = message;
            this.fixHint = fixHint;
            this.configKey = configKey;
        }

        public String getCode() { return code; }
        public String getSeverity() { return severity; }
        public String getMessage() { return message; }
        public String getFixHint() { return fixHint; }
        public String getConfigKey() { return configKey; }
    }

    /**
     * Detects the project type and framework from the extracted path.
     * Returns a DetectionResult with framework, build tool, root folder, metadata, and warnings.
     */
    public DetectionResult detectProject(String extractedPath) throws IOException {
        Path projectPath = Paths.get(extractedPath);

        // First, find the actual project root folder
        String rootFolder = findRootFolder(projectPath);
        Path rootPath = Paths.get(rootFolder);

        List<DeploymentWarning> warnings = new ArrayList<>();

        // Check for each framework in priority order
        // Spring Boot (Maven)
        if (hasPomXml(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("hasPomXml", true);
            String dbType = detectDatabaseType(rootPath);
            meta.put("databaseType", dbType);
            meta.put("dependencyCount", countMavenDependencies(rootPath));
            meta.put("hasActuator", hasActuator(rootPath));
            meta.put("hasScheduled", hasScheduledAnnotation(rootPath));
            warnings.addAll(collectSpringBootWarnings(rootPath, dbType));
            return new DetectionResult(Framework.SPRINGBOOT_MAVEN, BuildTool.MAVEN, rootFolder, meta, warnings);
        }

        // Spring Boot (Gradle)
        if (hasGradleBuild(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("hasGradleBuild", true);
            String dbType = detectDatabaseType(rootPath);
            meta.put("databaseType", dbType);
            meta.put("dependencyCount", countGradleDependencies(rootPath));
            meta.put("hasActuator", hasActuator(rootPath));
            meta.put("hasScheduled", hasScheduledAnnotation(rootPath));
            warnings.addAll(collectSpringBootWarnings(rootPath, dbType));
            return new DetectionResult(Framework.SPRINGBOOT_GRADLE, BuildTool.GRADLE, rootFolder, meta, warnings);
        }

        // Node.js
        if (hasPackageJson(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("packageManager", detectPackageManager(rootPath));
            meta.put("scripts", readPackageJsonScripts(rootPath));
            meta.put("dependencies", readPackageJsonDependencies(rootPath));
            meta.put("hasExpress", hasExpressDependency(rootPath));
            meta.put("hasNextjs", hasNextjsDependency(rootPath));
            warnings.addAll(collectNodeJsWarnings(rootPath));
            return new DetectionResult(Framework.NODEJS, detectPackageManagerEnum(rootPath), rootFolder, meta, warnings);
        }

        // Python
        if (hasPythonProject(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("hasRequirementsTxt", Files.exists(rootPath.resolve("requirements.txt")));
            meta.put("hasPyprojectToml", Files.exists(rootPath.resolve("pyproject.toml")));
            meta.put("hasSetupPy", Files.exists(rootPath.resolve("setup.py")));
            meta.put("framework", detectPythonFramework(rootPath));
            meta.put("entryPoint", detectPythonEntryPoint(rootPath));
            warnings.addAll(collectPythonWarnings(rootPath));
            return new DetectionResult(Framework.PYTHON, detectPythonBuildTool(rootPath), rootFolder, meta, warnings);
        }

        // Go
        if (hasGoMod(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("moduleName", readGoModuleName(rootPath));
            meta.put("dependencies", readGoDependencies(rootPath));
            meta.put("hasMain", hasGoMain(rootPath));
            warnings.addAll(collectGoWarnings(rootPath));
            return new DetectionResult(Framework.GOLANG, BuildTool.GO_MODULES, rootFolder, meta, warnings);
        }

        // Static website (HTML files)
        if (hasAnyHtmlFile(rootPath)) {
            Map<String, Object> meta = new HashMap<>();
            meta.put("htmlCount", countFilesByExtension(rootPath, ".html"));
            meta.put("jsCount", countFilesByExtension(rootPath, ".js"));
            meta.put("cssCount", countFilesByExtension(rootPath, ".css"));
            meta.put("hasPackageJson", hasPackageJson(rootPath)); // Could be a built static site
            warnings.addAll(collectStaticWarnings(rootPath));
            return new DetectionResult(Framework.STATIC, BuildTool.NONE, rootFolder, meta, warnings);
        }

        return new DetectionResult(Framework.UNKNOWN, BuildTool.NONE, rootFolder, Collections.emptyMap(), warnings);
    }

    // ==================== Warning Collection Methods ====================

    /**
     * Collects Lambda deployment warnings for Spring Boot projects.
     */
    private List<DeploymentWarning> collectSpringBootWarnings(Path rootPath, String dbType) {
        List<DeploymentWarning> warnings = new ArrayList<>();

        // SQLite in Lambda - file system is ephemeral
        if ("SQLITE".equalsIgnoreCase(dbType) || dbType.toLowerCase().contains("sqlite")) {
            warnings.add(new DeploymentWarning(
                "SQLITE_IN_LAMBDA",
                "ERROR",
                "SQLite database detected - Lambda filesystem is ephemeral, data will be lost on cold start",
                "Use H2 (in-memory) for dev, or configure RDS/DynamoDB for production",
                "spring.datasource.url"
            ));
        }

        // Detect placeholder environment variables in application.properties
        Path propsPath = rootPath.resolve("src/main/resources/application.properties");
        if (Files.exists(propsPath)) {
            try {
                String content = Files.readString(propsPath);
                // Find ${...} placeholders that aren't Spring config
                java.util.regex.Pattern pattern = java.util.regex.Pattern.compile("\\$\\{([^}]+)\\}");
                java.util.regex.Matcher matcher = pattern.matcher(content);
                while (matcher.find()) {
                    String placeholder = matcher.group(1);
                    if (isExternalPlaceholder(placeholder)) {
                        warnings.add(new DeploymentWarning(
                            "MISSING_ENV_VAR",
                            "WARNING",
                            "Placeholder '" + placeholder + "' found - will not resolve in Lambda without environment variable",
                            "Set " + placeholder + " in Lambda environment variables or add .env file to project",
                            placeholder
                        ));
                    }
                }
            } catch (Exception ignored) {}
        }

        // Check for scheduled jobs (won't work in Lambda without EventBridge)
        if (hasScheduledAnnotation(rootPath)) {
            warnings.add(new DeploymentWarning(
                "SCHEDULED_JOBS_IN_LAMBDA",
                "WARNING",
                "@Scheduled annotations detected - Lambda doesn't support background cron jobs natively",
                "Use AWS EventBridge Scheduler to trigger Lambda on a schedule",
                "@Scheduled"
            ));
        }

        return warnings;
    }

    private boolean isExternalPlaceholder(String placeholder) {
        String lower = placeholder.toLowerCase();
        // Skip Spring internal placeholders
        return !lower.startsWith("spring.") &&
               !lower.startsWith("server.") &&
               !lower.startsWith("management.") &&
               !lower.startsWith("logging.") &&
               !lower.startsWith("hibernate.") &&
               !lower.startsWith("jpa.") &&
               !lower.startsWith("flyway.") &&
               !lower.startsWith("liquibase.") &&
               !lower.startsWith("aws.") &&
               !lower.startsWith("cloud.");
    }

    /**
     * Collects Lambda deployment warnings for Node.js projects.
     */
    private List<DeploymentWarning> collectNodeJsWarnings(Path rootPath) {
        List<DeploymentWarning> warnings = new ArrayList<>();

        // Check for file system dependencies (local file reads/writes)
        try {
            Path pkgPath = rootPath.resolve("package.json");
            if (Files.exists(pkgPath)) {
                String content = Files.readString(pkgPath).toLowerCase();
                if (content.contains("\"sqlite3\"") || content.contains("better-sqlite3")) {
                    warnings.add(new DeploymentWarning(
                        "SQLITE_IN_LAMBDA",
                        "ERROR",
                        "SQLite dependency detected - Lambda filesystem is ephemeral",
                        "Use DynamoDB, RDS, or in-memory store for Lambda",
                        "package.json dependencies"
                    ));
                }
            }
        } catch (Exception ignored) {}

        return warnings;
    }

    /**
     * Collects Lambda deployment warnings for Python projects.
     */
    private List<DeploymentWarning> collectPythonWarnings(Path rootPath) {
        List<DeploymentWarning> warnings = new ArrayList<>();

        // Check for SQLite in requirements
        try {
            Path reqPath = rootPath.resolve("requirements.txt");
            if (Files.exists(reqPath)) {
                String content = Files.readString(reqPath).toLowerCase();
                if (content.contains("sqlite3") || content.contains("sqlite")) {
                    warnings.add(new DeploymentWarning(
                        "SQLITE_IN_LAMBDA",
                        "ERROR",
                        "SQLite dependency detected - Lambda filesystem is ephemeral",
                        "Use DynamoDB, RDS, or in-memory store for Lambda",
                        "requirements.txt"
                    ));
                }
            }
        } catch (Exception ignored) {}

        return warnings;
    }

    /**
     * Collects Lambda deployment warnings for Go projects.
     */
    private List<DeploymentWarning> collectGoWarnings(Path rootPath) {
        List<DeploymentWarning> warnings = new ArrayList<>();

        // Check for SQLite in go.mod
        try {
            Path goModPath = rootPath.resolve("go.mod");
            if (Files.exists(goModPath)) {
                String content = Files.readString(goModPath).toLowerCase();
                if (content.contains("sqlite3") || content.contains("sqlite")) {
                    warnings.add(new DeploymentWarning(
                        "SQLITE_IN_LAMBDA",
                        "ERROR",
                        "SQLite dependency detected - Lambda filesystem is ephemeral",
                        "Use DynamoDB, RDS, or in-memory store for Lambda",
                        "go.mod"
                    ));
                }
            }
        } catch (Exception ignored) {}

        return warnings;
    }

    /**
     * Collects Lambda deployment warnings for Static projects.
     */
    private List<DeploymentWarning> collectStaticWarnings(Path rootPath) {
        List<DeploymentWarning> warnings = new ArrayList<>();

        // Check for large files that might exceed Lambda/S3 limits
        try {
            Files.walk(rootPath)
                .filter(Files::isRegularFile)
                .forEach(p -> {
                    try {
                        long size = Files.size(p);
                        if (size > 50 * 1024 * 1024) { // 50MB
                            warnings.add(new DeploymentWarning(
                                "LARGE_FILE",
                                "WARNING",
                                "Large file detected: " + rootPath.relativize(p) + " (" + (size / 1024 / 1024) + "MB)",
                                "Files > 50MB may exceed Lambda/S3 limits. Consider CDN for large assets.",
                                "file size"
                            ));
                        }
                    } catch (Exception ignored) {}
                });
        } catch (Exception ignored) {}

        return warnings;
    }

    // Legacy method for backward compatibility
    public String detectProjectType(String extractedPath) throws IOException {
        return detectProject(extractedPath).getFramework().getValue();
    }

    /**
     * Finds the actual project root folder by looking for marker files.
     */
    public String findRootFolder(String extractedPath) throws IOException {
        Path projectPath = Paths.get(extractedPath);
        return findRootFolder(projectPath);
    }

    private String findRootFolder(Path projectPath) throws IOException {
        // Check for marker files at current level
        if (hasMarkerFiles(projectPath)) {
            return projectPath.toString();
        }

        // If extracted to a single subdirectory, check that
        try (Stream<Path> paths = Files.list(projectPath)) {
            long dirCount = paths.filter(Files::isDirectory).count();
            if (dirCount == 1) {
                Path subDir = Files.list(projectPath)
                        .filter(Files::isDirectory)
                        .findFirst()
                        .orElse(projectPath);
                if (hasMarkerFiles(subDir)) {
                    return subDir.toString();
                }
                // Recursively check nested single directories (e.g., zip root -> project folder -> actual project)
                return findRootFolder(subDir);
            }
        }

        return projectPath.toString();
    }

    private boolean hasMarkerFiles(Path path) {
        try {
            return Files.exists(path.resolve("pom.xml")) ||
                   Files.exists(path.resolve("build.gradle")) ||
                   Files.exists(path.resolve("build.gradle.kts")) ||
                   Files.exists(path.resolve("package.json")) ||
                   Files.exists(path.resolve("requirements.txt")) ||
                   Files.exists(path.resolve("pyproject.toml")) ||
                   Files.exists(path.resolve("setup.py")) ||
                   Files.exists(path.resolve("go.mod")) ||
                   hasHtmlAtRoot(path);
        } catch (IOException e) {
            return false;
        }
    }

    // ==================== Framework Detection Helpers ====================

    private boolean hasPomXml(Path path) {
        return Files.exists(path.resolve("pom.xml"));
    }

    private boolean hasGradleBuild(Path path) {
        return Files.exists(path.resolve("build.gradle")) ||
               Files.exists(path.resolve("build.gradle.kts"));
    }

    private boolean hasPackageJson(Path path) {
        return Files.exists(path.resolve("package.json"));
    }

    private boolean hasPythonProject(Path path) {
        return Files.exists(path.resolve("requirements.txt")) ||
               Files.exists(path.resolve("pyproject.toml")) ||
               Files.exists(path.resolve("setup.py"));
    }

    private boolean hasGoMod(Path path) {
        return Files.exists(path.resolve("go.mod"));
    }

    private boolean hasAnyHtmlFile(Path path) throws IOException {
        return Files.walk(path)
                .filter(Files::isRegularFile)
                .map(p -> p.getFileName().toString().toLowerCase())
                .anyMatch(name -> name.endsWith(".html") || name.endsWith(".htm"));
    }

    private boolean hasHtmlAtRoot(Path path) throws IOException {
        try (Stream<Path> paths = Files.list(path)) {
            return paths
                    .filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString().toLowerCase())
                    .anyMatch(name -> name.endsWith(".html") || name.endsWith(".htm"));
        }
    }

    // ==================== Metadata Extraction ====================

    private String detectDatabaseType(Path path) {
        try {
            Path propsPath = path.resolve("src/main/resources/application.properties");
            if (Files.exists(propsPath)) {
                String content = Files.readString(propsPath).toLowerCase();
                if (content.contains("postgresql")) return "POSTGRESQL";
                if (content.contains("mysql")) return "MYSQL";
                if (content.contains("mongodb")) return "MONGODB";
                if (content.contains("mariadb")) return "MARIADB";
                if (content.contains("oracle")) return "ORACLE";
                if (content.contains("sqlserver")) return "SQLSERVER";
                if (content.contains("sqlite")) return "SQLITE";
                if (content.contains("h2")) return "H2";
            }
        } catch (Exception ignored) {}
        return "NONE";
    }

    private int countMavenDependencies(Path path) {
        try {
            Path pomPath = path.resolve("pom.xml");
            if (Files.exists(pomPath)) {
                String content = Files.readString(pomPath);
                return (int) content.lines()
                        .filter(l -> l.contains("<dependency>"))
                        .count();
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private int countGradleDependencies(Path path) {
        try {
            Path gradlePath = path.resolve("build.gradle");
            if (!Files.exists(gradlePath)) {
                gradlePath = path.resolve("build.gradle.kts");
            }
            if (Files.exists(gradlePath)) {
                String content = Files.readString(gradlePath);
                return (int) content.lines()
                        .filter(l -> l.trim().startsWith("implementation") ||
                                    l.trim().startsWith("compile") ||
                                    l.trim().startsWith("api "))
                        .count();
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private boolean hasActuator(Path path) {
        try {
            Path pomPath = path.resolve("pom.xml");
            if (Files.exists(pomPath)) {
                String content = Files.readString(pomPath).toLowerCase();
                return content.contains("spring-boot-starter-actuator");
            }
            Path gradlePath = path.resolve("build.gradle");
            if (!Files.exists(gradlePath)) {
                gradlePath = path.resolve("build.gradle.kts");
            }
            if (Files.exists(gradlePath)) {
                String content = Files.readString(gradlePath).toLowerCase();
                return content.contains("spring-boot-starter-actuator");
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean hasScheduledAnnotation(Path path) {
        try {
            return Files.walk(path)
                    .filter(p -> p.toString().endsWith(".java"))
                    .anyMatch(p -> {
                        try {
                            return Files.readString(p).contains("@Scheduled");
                        } catch (Exception e) { return false; }
                    });
        } catch (Exception ignored) {}
        return false;
    }

    private BuildTool detectPackageManagerEnum(Path path) {
        if (Files.exists(path.resolve("pnpm-lock.yaml"))) return BuildTool.PNPM;
        if (Files.exists(path.resolve("yarn.lock"))) return BuildTool.YARN;
        return BuildTool.NPM;
    }

    private String detectPackageManager(Path path) {
        if (Files.exists(path.resolve("pnpm-lock.yaml"))) return "pnpm";
        if (Files.exists(path.resolve("yarn.lock"))) return "yarn";
        return "npm";
    }

    private Map<String, Object> readPackageJsonScripts(Path path) {
        Map<String, Object> scripts = new HashMap<>();
        try {
            Path pkgPath = path.resolve("package.json");
            if (Files.exists(pkgPath)) {
                String content = Files.readString(pkgPath);
                // Simple JSON parsing for scripts section
                int scriptsStart = content.indexOf("\"scripts\"");
                if (scriptsStart > 0) {
                    int braceStart = content.indexOf("{", scriptsStart);
                    int braceEnd = findMatchingBrace(content, braceStart);
                    if (braceStart > 0 && braceEnd > braceStart) {
                        scripts.put("raw", content.substring(braceStart, braceEnd + 1));
                    }
                }
            }
        } catch (Exception ignored) {}
        return scripts;
    }

    private Map<String, Object> readPackageJsonDependencies(Path path) {
        Map<String, Object> deps = new HashMap<>();
        try {
            Path pkgPath = path.resolve("package.json");
            if (Files.exists(pkgPath)) {
                String content = Files.readString(pkgPath);
                int depsStart = content.indexOf("\"dependencies\"");
                if (depsStart > 0) {
                    int braceStart = content.indexOf("{", depsStart);
                    int braceEnd = findMatchingBrace(content, braceStart);
                    if (braceStart > 0 && braceEnd > braceStart) {
                        deps.put("raw", content.substring(braceStart, braceEnd + 1));
                    }
                }
            }
        } catch (Exception ignored) {}
        return deps;
    }

    private boolean hasExpressDependency(Path path) {
        try {
            Path pkgPath = path.resolve("package.json");
            if (Files.exists(pkgPath)) {
                String content = Files.readString(pkgPath).toLowerCase();
                return content.contains("\"express\"");
            }
        } catch (Exception ignored) {}
        return false;
    }

    private boolean hasNextjsDependency(Path path) {
        try {
            Path pkgPath = path.resolve("package.json");
            if (Files.exists(pkgPath)) {
                String content = Files.readString(pkgPath).toLowerCase();
                return content.contains("\"next\"");
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String detectPythonFramework(Path path) {
        try {
            String reqContent = "";
            Path reqPath = path.resolve("requirements.txt");
            if (Files.exists(reqPath)) {
                reqContent = Files.readString(reqPath).toLowerCase();
            }
            Path pyprojectPath = path.resolve("pyproject.toml");
            if (Files.exists(pyprojectPath)) {
                reqContent += "\n" + Files.readString(pyprojectPath).toLowerCase();
            }
            if (reqContent.contains("fastapi")) return "FASTAPI";
            if (reqContent.contains("flask")) return "FLASK";
            if (reqContent.contains("django")) return "DJANGO";
            if (reqContent.contains("starlette")) return "STARLETTE";
        } catch (Exception ignored) {}
        return "UNKNOWN";
    }

    private String detectPythonEntryPoint(Path path) {
        try {
            return Files.walk(path)
                    .filter(p -> p.getFileName().toString().endsWith(".py"))
                    .filter(p -> {
                        try {
                            String content = Files.readString(p);
                            return content.contains("if __name__ == \"__main__\"") ||
                                   content.contains("app.run") ||
                                   content.contains("uvicorn.run") ||
                                   content.contains("gunicorn");
                        } catch (Exception e) { return false; }
                    })
                    .map(p -> path.relativize(p).toString())
                    .findFirst()
                    .orElse("main.py");
        } catch (Exception ignored) {}
        return "main.py";
    }

    private BuildTool detectPythonBuildTool(Path path) {
        if (Files.exists(path.resolve("pyproject.toml"))) return BuildTool.POETRY;
        return BuildTool.PIP;
    }

    private String readGoModuleName(Path path) {
        try {
            Path goModPath = path.resolve("go.mod");
            if (Files.exists(goModPath)) {
                return Files.lines(goModPath)
                        .filter(l -> l.startsWith("module "))
                        .map(l -> l.substring(7).trim())
                        .findFirst()
                        .orElse("unknown");
            }
        } catch (Exception ignored) {}
        return "unknown";
    }

    private Map<String, Object> readGoDependencies(Path path) {
        Map<String, Object> deps = new HashMap<>();
        try {
            Path goModPath = path.resolve("go.mod");
            if (Files.exists(goModPath)) {
                String content = Files.readString(goModPath);
                int requireStart = content.indexOf("require (");
                if (requireStart > 0) {
                    int parenEnd = content.indexOf(")", requireStart);
                    if (parenEnd > requireStart) {
                        deps.put("raw", content.substring(requireStart, parenEnd + 1));
                    }
                }
            }
        } catch (Exception ignored) {}
        return deps;
    }

    private boolean hasGoMain(Path path) {
        try {
            return Files.walk(path)
                    .filter(p -> p.getFileName().toString().endsWith(".go"))
                    .anyMatch(p -> {
                        try {
                            return Files.readString(p).contains("func main()");
                        } catch (Exception e) { return false; }
                    });
        } catch (Exception ignored) {}
        return false;
    }

    private int countFilesByExtension(Path path, String extension) {
        try {
            return (int) Files.walk(path)
                    .filter(Files::isRegularFile)
                    .filter(p -> p.toString().toLowerCase().endsWith(extension))
                    .count();
        } catch (Exception e) {
            return 0;
        }
    }

    private int findMatchingBrace(String content, int openBraceIndex) {
        int count = 0;
        for (int i = openBraceIndex; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '{') count++;
            else if (c == '}') {
                count--;
                if (count == 0) return i;
            }
        }
        return -1;
    }
}