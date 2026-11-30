package com.sail.service;

import com.sail.aws.ApiGatewayService;
import com.sail.aws.LambdaService;
import com.sail.aws.LambdaDatabaseConfigurationService;
import com.sail.aws.LambdaDatabaseConfigurationService.DatabaseType;
import com.sail.aws.SamCliService;
import com.sail.dto.DeployResult;
import com.sail.model.ProjectInfo;
import com.sail.repository.ProjectInfoRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

@Service
public class SpringDeployService {

    private final LambdaService lambdaService;
    private final ApiGatewayService apiGatewayService;
    private final SamCliService samCliService;
    private final ProjectInfoRepository projectInfoRepository;
    private final LambdaAdapterService lambdaAdapterService;
    private final LambdaDatabaseConfigurationService dbConfigService;
    private final RollbackService rollbackService;
    private final String region;
    private final String buildDir;

    public SpringDeployService(LambdaService lambdaService,
                               ApiGatewayService apiGatewayService,
                               SamCliService samCliService,
                               ProjectInfoRepository projectInfoRepository,
                               LambdaAdapterService lambdaAdapterService,
                               LambdaDatabaseConfigurationService dbConfigService,
                               RollbackService rollbackService,
                               @Value("${aws.region}") String region,
                               @Value("${sail.temp.build.dir}") String buildDir) {
        this.lambdaService = lambdaService;
        this.apiGatewayService = apiGatewayService;
        this.samCliService = samCliService;
        this.projectInfoRepository = projectInfoRepository;
        this.lambdaAdapterService = lambdaAdapterService;
        this.dbConfigService = dbConfigService;
        this.rollbackService = rollbackService;
        this.region = region;
        this.buildDir = buildDir;
    }

    public DeployResult deploySpringBoot(String projectId, Map<String, String> envVars) {
        DeployResult result = new DeployResult();
        // Will be set to actual project type after loading projectInfo
        RollbackService.DeploymentTracker tracker = rollbackService.startTracking(projectId);
        ProjectInfo projectInfo = null;

        try {
            projectInfo = projectInfoRepository.findById(projectId)
                    .orElseThrow(() -> new RuntimeException("Project not found: " + projectId));

            String projectType = projectInfo.getProjectType();
            if (!"SPRINGBOOT".equals(projectType) &&
                !"SPRINGBOOT_MAVEN".equals(projectType) &&
                !"SPRINGBOOT_GRADLE".equals(projectType)) {
                throw new RuntimeException("Project is not a Spring Boot application: " + projectType);
            }
            result.setDeploymentType(projectType);

            String projectPath = projectInfo.getExtractedPath();

            // Step 0: Detect database type from project
            DatabaseType dbType = detectDatabaseType(projectPath, projectType);
            System.out.println("Detected database type: " + dbType);

            // Step 1: Prepare project for Lambda (inject deps + handler)
            String handlerFqn;
            if ("SPRINGBOOT_GRADLE".equals(projectType)) {
                handlerFqn = prepareGradleProjectForLambda(projectPath);
            } else {
                handlerFqn = lambdaAdapterService.prepareProjectForLambda(projectPath);
            }

            // Step 1.5: Merge user-provided env vars with auto-detected ones
            Map<String, String> mergedEnvVars = new HashMap<>();
            if (envVars != null) {
                mergedEnvVars.putAll(envVars);
            }
            Map<String, String> autoDetectedEnvVars = extractEnvironmentVariables(projectPath);
            mergedEnvVars.putAll(autoDetectedEnvVars);
            System.out.println("Merged environment variables for Lambda: " + mergedEnvVars.keySet());
            System.out.println("Using Lambda handler: " + handlerFqn);

            // Step 2: Build the project (now Lambda-ready)
            File jarFile = buildProject(projectPath, projectType);

            // Step 3: Generate function name
            String functionName = lambdaService.generateFunctionName();

            // Step 4: Create Lambda function with intelligent database configuration + merged env vars
            String functionArn = lambdaService.createFunction(functionName, jarFile, handlerFqn, dbType, mergedEnvVars);
            tracker.track(RollbackService.TYPE_LAMBDA_FUNCTION, functionName);

            // Step 5: Create API Gateway
            String apiName = apiGatewayService.generateApiName();
            String apiId = apiGatewayService.createRestApi(apiName);
            tracker.track(RollbackService.TYPE_API_GATEWAY, apiId);

            // Step 6: Allow API Gateway to invoke Lambda
            lambdaService.addInvokePermissionForApi(functionArn, apiId, region);

            // Step 7: Create proxy resource + ANY method + Lambda proxy integration + deployment + stage
            String stageName = "prod";
            String apiUrl = apiGatewayService.setupLambdaProxy(apiId, functionArn, stageName);

            // Update project status & persist ledger
            projectInfo.setStatus("DEPLOYED");
            projectInfoRepository.save(projectInfo);
            tracker.persistOnSuccess();

            // Fill result
            result.setLambdaName(functionName);
            result.setApiUrl(apiUrl);
            result.setRegion(region);
            result.setStatus("SUCCESS");
            return result;

        } catch (Exception e) {
            String rollbackSummary = tracker.rollbackAll();
            if (projectInfo != null) {
                projectInfo.setStatus("FAILED");
                projectInfoRepository.save(projectInfo);
            }
            result.setStatus("FAILED");
            result.setErrorMessage(e.getMessage());
            result.setRollbackSummary(rollbackSummary);
            return result;
        }
    }

    /**
     * Detects database type from application.properties and build files (pom.xml or build.gradle)
     */
    private DatabaseType detectDatabaseType(String projectPath, String projectType) {
        try {
            // First, check application.properties
            Path propsPath = Paths.get(projectPath, "src", "main", "resources", "application.properties");

            if (Files.exists(propsPath)) {
                Properties props = new Properties();
                try (FileInputStream fis = new FileInputStream(propsPath.toFile())) {
                    props.load(fis);
                }

                String datasourceUrl = props.getProperty("spring.datasource.url");
                if (datasourceUrl != null) {
                    datasourceUrl = datasourceUrl.toLowerCase();

                    if (datasourceUrl.contains("h2:")) {
                        System.out.println("Detected H2 database from datasource URL");
                        return DatabaseType.H2;
                    } else if (datasourceUrl.contains("mysql:")) {
                        System.out.println("Detected MySQL database from datasource URL");
                        return DatabaseType.MYSQL;
                    } else if (datasourceUrl.contains("postgresql:")) {
                        System.out.println("Detected PostgreSQL database from datasource URL");
                        return DatabaseType.POSTGRESQL;
                    } else if (datasourceUrl.contains("mongodb:")) {
                        System.out.println("Detected MongoDB from datasource URL");
                        return DatabaseType.MONGODB;
                    } else if (datasourceUrl.contains("mariadb:")) {
                        System.out.println("Detected MariaDB database from datasource URL");
                        return DatabaseType.MARIADB;
                    } else if (datasourceUrl.contains("oracle:")) {
                        System.out.println("Detected Oracle database from datasource URL");
                        return DatabaseType.ORACLE;
                    } else if (datasourceUrl.contains("sqlserver:")) {
                        System.out.println("Detected SQL Server from datasource URL");
                        return DatabaseType.SQLSERVER;
                    }
                }
            }

            // Fallback: check build file dependencies (pom.xml for Maven, build.gradle for Gradle)
            if ("SPRINGBOOT_GRADLE".equals(projectType)) {
                System.out.println("No datasource URL found, checking build.gradle dependencies");
                return detectFromGradleDependencies(projectPath);
            } else {
                System.out.println("No datasource URL found, checking pom.xml dependencies");
                return detectFromPomDependencies(projectPath);
            }

        } catch (Exception e) {
            System.out.println("Could not detect database type, defaulting to H2: " + e.getMessage());
            return DatabaseType.H2;
        }
    }

    /**
     * Prepares a Gradle Spring Boot project for Lambda by:
     * 1. Adding Lambda dependencies to build.gradle
     * 2. Creating the StreamLambdaHandler class
     * 3. Injecting CORS configuration
     */
    private String prepareGradleProjectForLambda(String projectRootPath) throws IOException {
        Path projectRoot = Paths.get(projectRootPath);

        // 1. Find main @SpringBootApplication class
        Path mainAppPath = findSpringBootApplicationClass(projectRoot);
        if (mainAppPath == null) {
            throw new RuntimeException("@SpringBootApplication class not found under " + projectRoot);
        }

        String packageName = extractPackageName(mainAppPath);
        String mainClassSimpleName = mainAppPath.getFileName().toString().replace(".java", "");
        String handlerClassSimpleName = "StreamLambdaHandler";

        // 2. Add Lambda dependencies to build.gradle (or build.gradle.kts)
        updateGradleWithLambdaDependencies(projectRoot);

        // 3. Create handler class in same package
        createHandlerClass(projectRoot, packageName, mainClassSimpleName, handlerClassSimpleName);

        // 4. Inject global CORS configuration
        injectCorsConfiguration(projectRoot, packageName);

        // 5. Return handler FQN
        String handlerFqn = packageName + "." + handlerClassSimpleName + "::handleRequest";
        System.out.println("Prepared Gradle Lambda handler: " + handlerFqn);
        return handlerFqn;
    }

    /**
     * Adds Lambda dependencies to build.gradle or build.gradle.kts
     */
    private void updateGradleWithLambdaDependencies(Path projectRoot) throws IOException {
        Path gradlePath = projectRoot.resolve("build.gradle");
        Path gradleKtsPath = projectRoot.resolve("build.gradle.kts");
        Path buildFile = Files.exists(gradlePath) ? gradlePath : (Files.exists(gradleKtsPath) ? gradleKtsPath : null);

        if (buildFile == null) {
            System.out.println("No build.gradle or build.gradle.kts found, skipping dependency injection");
            return;
        }

        String content = Files.readString(buildFile, StandardCharsets.UTF_8);
        boolean changed = false;

        // Check if Lambda dependencies already exist
        if (!content.contains("aws-serverless-java-container-springboot3")) {
            String depsToAdd = """

                // Added by SAIL for AWS Lambda + API Gateway support
                implementation 'com.amazonaws.serverless:aws-serverless-java-container-springboot3:2.1.7'
                implementation 'com.amazonaws:aws-lambda-java-core:1.2.3'
                """;

            // Find the dependencies block and add after it
            int depsIdx = content.indexOf("dependencies {");
            if (depsIdx != -1) {
                // Find the closing brace of dependencies block
                int braceCount = 0;
                int insertIdx = -1;
                for (int i = depsIdx; i < content.length(); i++) {
                    char c = content.charAt(i);
                    if (c == '{') braceCount++;
                    else if (c == '}') {
                        braceCount--;
                        if (braceCount == 0) {
                            insertIdx = i;
                            break;
                        }
                    }
                }

                if (insertIdx != -1) {
                    content = content.substring(0, insertIdx) + depsToAdd + "\n" + content.substring(insertIdx);
                    changed = true;
                    System.out.println("Injected Lambda dependencies into " + buildFile.getFileName());
                }
            }
        }

        // Spring Boot's bootJar already creates a fat JAR - no Shadow plugin needed
        // The Spring Boot plugin is already applied in the test project

        if (changed) {
            Files.writeString(buildFile, content, StandardCharsets.UTF_8);
            System.out.println("Updated " + buildFile.getFileName() + " at " + buildFile);
        } else {
            System.out.println(buildFile.getFileName() + " already contains Lambda deps, no changes made");
        }
    }

    // Copy of helper methods from LambdaAdapterService (to avoid dependency on Maven-specific service)

    private Path findSpringBootApplicationClass(Path projectRoot) throws IOException {
        Path srcMainJava = projectRoot.resolve("src/main/java");
        if (!Files.exists(srcMainJava)) {
            return null;
        }

        try (Stream<Path> paths = Files.walk(srcMainJava)) {
            return paths
                    .filter(p -> p.getFileName().toString().endsWith("Application.java"))
                    .filter(Files::isRegularFile)
                    .filter(this::fileContainsSpringBootApplication)
                    .findFirst()
                    .orElse(null);
        }
    }

    private boolean fileContainsSpringBootApplication(Path javaFile) {
        try {
            String content = Files.readString(javaFile);
            return content.contains("@SpringBootApplication");
        } catch (IOException e) {
            return false;
        }
    }

    private String extractPackageName(Path javaFile) throws IOException {
        List<String> lines = Files.readAllLines(javaFile);
        for (String line : lines) {
            line = line.trim();
            if (line.startsWith("package ")) {
                line = line.substring("package ".length()).trim();
                if (line.endsWith(";")) {
                    line = line.substring(0, line.length() - 1);
                }
                return line;
            }
        }
        throw new RuntimeException("Could not find package declaration in " + javaFile);
    }

    private void createHandlerClass(Path projectRoot,
                                    String packageName,
                                    String mainClassSimpleName,
                                    String handlerClassSimpleName) throws IOException {

        String packagePath = packageName.replace('.', '/');
        Path handlerDir = projectRoot.resolve("src/main/java").resolve(packagePath);
        Files.createDirectories(handlerDir);

        Path handlerFile = handlerDir.resolve(handlerClassSimpleName + ".java");
        if (Files.exists(handlerFile)) {
            System.out.println("Handler class already exists: " + handlerFile);
            return;
        }

        String handlerSource = """
                package %s;

                import com.amazonaws.serverless.exceptions.ContainerInitializationException;
                import com.amazonaws.serverless.proxy.model.AwsProxyRequest;
                import com.amazonaws.serverless.proxy.model.AwsProxyResponse;
                import com.amazonaws.serverless.proxy.spring.SpringBootLambdaContainerHandler;
                import com.amazonaws.services.lambda.runtime.Context;
                import com.amazonaws.services.lambda.runtime.RequestStreamHandler;

                import java.io.IOException;
                import java.io.InputStream;
                import java.io.OutputStream;

                /**
                 * Automatically generated by SAIL.
                 * Boots the Spring Boot application inside AWS Lambda and
                 * forwards API Gateway proxy events to Spring MVC controllers.
                 */
                public class %s implements RequestStreamHandler {

                    private static final SpringBootLambdaContainerHandler<AwsProxyRequest, AwsProxyResponse> handler;

                    static {
                        try {
                            handler = SpringBootLambdaContainerHandler.getAwsProxyHandler(%s.class);
                        } catch (ContainerInitializationException e) {
                            throw new RuntimeException("Could not initialize Spring Boot application", e);
                        }
                    }

                    @Override
                    public void handleRequest(InputStream input, OutputStream output, Context context) throws IOException {
                        handler.proxyStream(input, output, context);
                    }
                }
                """.formatted(packageName, handlerClassSimpleName, mainClassSimpleName);

        Files.writeString(handlerFile, handlerSource, StandardCharsets.UTF_8);
        System.out.println("Created Lambda handler class at " + handlerFile);
    }

    /**
     * Inject a global CORS configuration class into the user's Spring Boot project.
     */
    private void injectCorsConfiguration(Path projectRoot, String basePackage) {
        try {
            Path srcMainJava = projectRoot.resolve("src/main/java");
            if (!Files.exists(srcMainJava)) {
                System.out.println("CORS injection: src/main/java not found in " + projectRoot);
                return;
            }

            String configPackage = basePackage + ".config";
            String configPackagePath = configPackage.replace('.', '/');

            Path configDir = srcMainJava.resolve(configPackagePath);
            Files.createDirectories(configDir);

            Path configFile = configDir.resolve("SailCorsConfig.java");
            if (Files.exists(configFile)) {
                System.out.println("CORS injection: SailCorsConfig already exists at " + configFile);
                return;
            }

            String source = ""
                    + "package " + configPackage + ";\n\n"
                    + "import org.springframework.context.annotation.Configuration;\n"
                    + "import org.springframework.web.servlet.config.annotation.CorsRegistry;\n"
                    + "import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;\n\n"
                    + "@Configuration\n"
                    + "public class SailCorsConfig implements WebMvcConfigurer {\n"
                    + "    @Override\n"
                    + "    public void addCorsMappings(CorsRegistry registry) {\n"
                    + "        registry.addMapping(\"/**\")\n"
                    + "                .allowedOrigins(\"*\")\n"
                    + "                .allowedMethods(\"GET\", \"POST\", \"PUT\", \"DELETE\", \"OPTIONS\")\n"
                    + "                .allowedHeaders(\"*\")\n"
                    + "                .allowCredentials(false)\n"
                    + "                .maxAge(3600);\n"
                    + "    }\n"
                    + "}\n";

            Files.writeString(configFile, source, StandardCharsets.UTF_8);
            System.out.println("CORS injection: Created SailCorsConfig at " + configFile);

        } catch (Exception e) {
            System.out.println("CORS injection: Failed - " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * Detects database type from build.gradle dependencies as fallback
     */
    private DatabaseType detectFromGradleDependencies(String projectPath) {
        try {
            // Check both build.gradle and build.gradle.kts
            Path gradlePath = Paths.get(projectPath, "build.gradle");
            Path gradleKtsPath = Paths.get(projectPath, "build.gradle.kts");
            Path buildFile = Files.exists(gradlePath) ? gradlePath : (Files.exists(gradleKtsPath) ? gradleKtsPath : null);

            if (buildFile == null) {
                System.out.println("No build.gradle or build.gradle.kts found, defaulting to NONE");
                return DatabaseType.NONE;
            }

            String content = Files.readString(buildFile).toLowerCase();

            if (content.contains("h2") || content.contains("com.h2database")) {
                System.out.println("Detected H2 from build.gradle dependency");
                return DatabaseType.H2;
            } else if (content.contains("mysql") || content.contains("mysql-connector")) {
                System.out.println("Detected MySQL from build.gradle dependency");
                return DatabaseType.MYSQL;
            } else if (content.contains("postgresql") || content.contains("org.postgresql")) {
                System.out.println("Detected PostgreSQL from build.gradle dependency");
                return DatabaseType.POSTGRESQL;
            } else if (content.contains("mongodb") || content.contains("spring-boot-starter-data-mongodb")) {
                System.out.println("Detected MongoDB from build.gradle dependency");
                return DatabaseType.MONGODB;
            } else if (content.contains("mariadb")) {
                System.out.println("Detected MariaDB from build.gradle dependency");
                return DatabaseType.MARIADB;
            } else if (content.contains("ojdbc") || content.contains("oracle")) {
                System.out.println("Detected Oracle from build.gradle dependency");
                return DatabaseType.ORACLE;
            } else if (content.contains("mssql-jdbc") || content.contains("sqlserver")) {
                System.out.println("Detected SQL Server from build.gradle dependency");
                return DatabaseType.SQLSERVER;
            }

            System.out.println("No database dependency detected in build.gradle");
            return DatabaseType.NONE;

        } catch (Exception e) {
            System.out.println("Error reading build.gradle: " + e.getMessage());
            return DatabaseType.H2;
        }
    }

    /**
     * Detects database type from pom.xml dependencies as fallback
     */
    private DatabaseType detectFromPomDependencies(String projectPath) {
        try {
            Path pomPath = Paths.get(projectPath, "pom.xml");
            if (!Files.exists(pomPath)) {
                System.out.println("No pom.xml found, defaulting to NONE");
                return DatabaseType.NONE;
            }
            
            String pomContent = Files.readString(pomPath).toLowerCase();
            
            if (pomContent.contains("<artifactid>h2</artifactid>")) {
                System.out.println("Detected H2 from pom.xml dependency");
                return DatabaseType.H2;
            } else if (pomContent.contains("<artifactid>mysql-connector") || 
                       pomContent.contains("<artifactid>mysql</artifactid>")) {
                System.out.println("Detected MySQL from pom.xml dependency");
                return DatabaseType.MYSQL;
            } else if (pomContent.contains("<artifactid>postgresql</artifactid>")) {
                System.out.println("Detected PostgreSQL from pom.xml dependency");
                return DatabaseType.POSTGRESQL;
            } else if (pomContent.contains("<artifactid>mongodb") || 
                       pomContent.contains("spring-boot-starter-data-mongodb")) {
                System.out.println("Detected MongoDB from pom.xml dependency");
                return DatabaseType.MONGODB;
            } else if (pomContent.contains("<artifactid>mariadb")) {
                System.out.println("Detected MariaDB from pom.xml dependency");
                return DatabaseType.MARIADB;
            } else if (pomContent.contains("<artifactid>ojdbc") || 
                       pomContent.contains("oracle")) {
                System.out.println("Detected Oracle from pom.xml dependency");
                return DatabaseType.ORACLE;
            } else if (pomContent.contains("mssql-jdbc") || 
                       pomContent.contains("sqlserver")) {
                System.out.println("Detected SQL Server from pom.xml dependency");
                return DatabaseType.SQLSERVER;
            }
            
            System.out.println("No database dependency detected in pom.xml");
            return DatabaseType.NONE;
            
        } catch (Exception e) {
            System.out.println("Error reading pom.xml: " + e.getMessage());
            return DatabaseType.H2;
        }
    }

    // ---------- Build Helpers ----------

    private void runMavenBuild(Path projectDir) throws IOException, InterruptedException {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");

        // Detect Maven Wrapper (needs script + properties + jar)
        Path wrapperScript = isWindows
                ? projectDir.resolve("mvnw.cmd")
                : projectDir.resolve("mvnw");

        Path wrapperProps = projectDir.resolve(".mvn")
                .resolve("wrapper")
                .resolve("maven-wrapper.properties");

        Path wrapperJar = projectDir.resolve(".mvn")
                .resolve("wrapper")
                .resolve("maven-wrapper.jar");

        boolean hasWrapper = Files.exists(wrapperScript) && Files.exists(wrapperProps) && Files.exists(wrapperJar);

        ProcessBuilder pb;

        if (hasWrapper) {
            System.out.println("Using Maven Wrapper in: " + projectDir.toAbsolutePath());
            if (isWindows) {
                // On Windows, run mvnw.cmd via cmd.exe with full path
                pb = new ProcessBuilder("cmd.exe", "/c", wrapperScript.toAbsolutePath().toString(), "clean", "package", "-DskipTests", "-Dmaven.compiler.release=17", "-Dmaven.compiler.source=17", "-Dmaven.compiler.target=17");
            } else {
                // On Unix, make script executable and run it
                wrapperScript.toFile().setExecutable(true);
                pb = new ProcessBuilder(wrapperScript.toAbsolutePath().toString(), "clean", "package", "-DskipTests", "-Dmaven.compiler.release=17", "-Dmaven.compiler.source=17", "-Dmaven.compiler.target=17");
            }
        } else {
            System.out.println("Maven Wrapper not found or incomplete at " + projectDir.toAbsolutePath()
                    + " - falling back to global mvn");
            String mvnCmd = isWindows ? "mvn.cmd" : "mvn";
            pb = new ProcessBuilder(mvnCmd, "clean", "package", "-DskipTests", "-Dmaven.compiler.release=17", "-Dmaven.compiler.source=17", "-Dmaven.compiler.target=17");
        }

        pb.directory(projectDir.toFile());
        pb.inheritIO();  // see Maven output in console

        Process process = pb.start();
        int exitCode = process.waitFor();

        if (exitCode != 0) {
            throw new RuntimeException("Maven build failed with exit code " + exitCode);
        }
    }

    private File buildProject(String projectPath, String projectType) throws IOException, InterruptedException {
        Path projectDir = Paths.get(projectPath);

        if ("SPRINGBOOT_GRADLE".equals(projectType)) {
            System.out.println("Running Gradle build in: " + projectDir.toAbsolutePath());
            runGradleBuild(projectDir);

            Path buildLibsDir = projectDir.resolve("build").resolve("libs");
            if (!Files.exists(buildLibsDir) || !Files.isDirectory(buildLibsDir)) {
                throw new RuntimeException("build/libs directory not found after build: " + buildLibsDir);
            }

            return Files.walk(buildLibsDir)
                    .filter(p -> p.toString().endsWith(".jar") && !p.toString().contains("plain"))
                    .findFirst()
                    .map(Path::toFile)
                    .orElseThrow(() ->
                            new RuntimeException("JAR file not found after build in " + buildLibsDir));
        } else {
            System.out.println("Running Maven build in: " + projectDir.toAbsolutePath());
            runMavenBuild(projectDir);

            Path targetDir = projectDir.resolve("target");
            if (!Files.exists(targetDir) || !Files.isDirectory(targetDir)) {
                throw new RuntimeException("target directory not found after build: " + targetDir);
            }

            return Files.walk(targetDir)
                    .filter(p -> p.toString().endsWith(".jar") && !p.toString().contains("original"))
                    .findFirst()
                    .map(Path::toFile)
                    .orElseThrow(() ->
                            new RuntimeException("JAR file not found after build in " + targetDir));
        }
    }

    private void runGradleBuild(Path projectDir) throws IOException, InterruptedException {
        boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");

        // Detect Gradle Wrapper
        Path wrapperScript = isWindows
                ? projectDir.resolve("gradlew.bat")
                : projectDir.resolve("gradlew");

        boolean hasWrapper = Files.exists(wrapperScript);

        ProcessBuilder pb;

        if (hasWrapper) {
            System.out.println("Using Gradle Wrapper in: " + projectDir.toAbsolutePath());
            if (isWindows) {
                pb = new ProcessBuilder("cmd.exe", "/c", wrapperScript.toAbsolutePath().toString(), "build", "-x", "test");
            } else {
                wrapperScript.toFile().setExecutable(true);
                pb = new ProcessBuilder(wrapperScript.toAbsolutePath().toString(), "build", "-x", "test");
            }
        } else {
            System.out.println("Gradle Wrapper not found at " + projectDir.toAbsolutePath() + " - falling back to global gradle");
            String gradleCmd = isWindows ? "gradle.bat" : "gradle";
            pb = new ProcessBuilder(gradleCmd, "build", "-x", "test");
        }

        pb.directory(projectDir.toFile());
        pb.inheritIO();

        Process process = pb.start();
        int exitCode = process.waitFor();

        if (exitCode != 0) {
            throw new RuntimeException("Gradle build failed with exit code " + exitCode);
        }
    }

    /**
     * Extracts environment variables from the project.
     * Checks application.properties, application.yml, and .env files.
     * Returns a map of key-value pairs to pass to Lambda.
     */
    private Map<String, String> extractEnvironmentVariables(String projectPath) {
        Map<String, String> envVars = new HashMap<>();
        Path projectDir = Paths.get(projectPath);

        // 1. Check application.properties
        Path propsPath = projectDir.resolve("src/main/resources/application.properties");
        if (Files.exists(propsPath)) {
            try {
                Properties props = new Properties();
                try (FileInputStream fis = new FileInputStream(propsPath.toFile())) {
                    props.load(fis);
                }
                // Add all properties as environment variables (prefix with SPRING_ to avoid conflicts)
                props.forEach((key, value) -> {
                    String keyStr = key.toString();
                    String valueStr = value.toString();
                    // Skip internal/spring config, only pass custom properties
                    if (isCustomProperty(keyStr)) {
                        envVars.put(keyStr.toUpperCase().replace(".", "_"), valueStr);
                    }
                });
            } catch (Exception e) {
                System.out.println("Could not read application.properties: " + e.getMessage());
            }
        }

        // 2. Check .env file
        Path envPath = projectDir.resolve(".env");
        if (Files.exists(envPath)) {
            try {
                String content = Files.readString(envPath);
                for (String line : content.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int eqIdx = line.indexOf('=');
                    if (eqIdx > 0) {
                        String key = line.substring(0, eqIdx).trim();
                        String value = line.substring(eqIdx + 1).trim();
                        // Remove quotes if present
                        if ((value.startsWith("\"") && value.endsWith("\"")) ||
                            (value.startsWith("'") && value.endsWith("'"))) {
                            value = value.substring(1, value.length() - 1);
                        }
                        envVars.put(key.toUpperCase(), value);
                    }
                }
            } catch (Exception e) {
                System.out.println("Could not read .env file: " + e.getMessage());
            }
        }

        // 3. Check application.yml / application.yaml
        Path ymlPath = projectDir.resolve("src/main/resources/application.yml");
        Path yamlPath = projectDir.resolve("src/main/resources/application.yaml");
        Path ymlFile = Files.exists(ymlPath) ? ymlPath : (Files.exists(yamlPath) ? yamlPath : null);
        if (ymlFile != null) {
            try {
                // Simple YAML parsing for key: value pairs at root level
                String content = Files.readString(ymlFile);
                for (String line : content.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int colonIdx = line.indexOf(':');
                    if (colonIdx > 0 && !line.startsWith(" ")) { // Only root-level keys
                        String key = line.substring(0, colonIdx).trim();
                        String value = line.substring(colonIdx + 1).trim();
                        if (isCustomProperty(key)) {
                            envVars.put(key.toUpperCase().replace(".", "_"), value);
                        }
                    }
                }
            } catch (Exception e) {
                System.out.println("Could not read application.yml: " + e.getMessage());
            }
        }

        return envVars;
    }

    /**
     * Determines if a property is a custom/user-defined property (not internal Spring config).
     */
    private boolean isCustomProperty(String key) {
        String lower = key.toLowerCase();
        // Skip internal Spring/framework properties
        return !lower.startsWith("spring.") &&
               !lower.startsWith("server.") &&
               !lower.startsWith("management.") &&
               !lower.startsWith("logging.") &&
               !lower.startsWith("hibernate.") &&
               !lower.startsWith("datasource.") &&
               !lower.startsWith("jpa.") &&
               !lower.startsWith("flyway.") &&
               !lower.startsWith("liquibase.") &&
               !lower.startsWith("aws.") &&
               !lower.startsWith("cloud.") &&
               !lower.contains("password") &&
               !lower.contains("secret") &&
               !lower.contains("token");
    }
}