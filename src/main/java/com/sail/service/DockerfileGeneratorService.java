package com.sail.service;

import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;

@Service
public class DockerfileGeneratorService {

    /**
     * Generates a Dockerfile for the detected framework if one doesn't exist.
     * Returns the path to the Dockerfile.
     */
    public String generateDockerfile(String projectRoot, String framework, String buildTool, Map<String, String> metadata) throws IOException {
        Path rootPath = Paths.get(projectRoot);
        Path dockerfilePath = rootPath.resolve("Dockerfile");

        // If Dockerfile already exists, use it
        if (Files.exists(dockerfilePath)) {
            System.out.println("Dockerfile already exists at: " + dockerfilePath);
            return dockerfilePath.toString();
        }

        String dockerfileContent = switch (framework) {
            case "SPRINGBOOT_MAVEN" -> generateSpringBootMavenDockerfile(metadata);
            case "SPRINGBOOT_GRADLE" -> generateSpringBootGradleDockerfile(metadata);
            case "NODEJS" -> generateNodeJsDockerfile(metadata);
            case "PYTHON" -> generatePythonDockerfile(metadata);
            case "GOLANG" -> generateGoDockerfile(metadata);
            default -> throw new IllegalArgumentException("Unsupported framework for Dockerfile generation: " + framework);
        };

        Files.writeString(dockerfilePath, dockerfileContent);
        System.out.println("Generated Dockerfile for " + framework + " at: " + dockerfilePath);
        return dockerfilePath.toString();
    }

    /**
     * Generates a multi-stage Dockerfile for Spring Boot Maven projects.
     * Uses eclipse-temurin:17-jre-alpine for runtime.
     */
    private String generateSpringBootMavenDockerfile(Map<String, String> metadata) {
        boolean hasActuator = "true".equalsIgnoreCase(metadata.getOrDefault("hasActuator", "false"));

        String healthCheck;
        if (hasActuator) {
            healthCheck = "HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \\\n" +
                          "  CMD curl -f http://localhost:8080/actuator/health || exit 1\n";
        } else {
            healthCheck = "HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \\\n" +
                          "  CMD curl -f http://localhost:8080/ || exit 1\n";
        }

        return "# Build stage\n" +
               "FROM maven:3.9.6-eclipse-temurin-17 AS builder\n" +
               "WORKDIR /app\n" +
               "COPY pom.xml .\n" +
               "COPY src ./src\n" +
               "RUN mvn clean package -DskipTests\n" +
               "\n" +
               "# Runtime stage\n" +
               "FROM eclipse-temurin:17-jre-alpine\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Install curl for health checks\n" +
               "RUN apk add --no-cache curl\n" +
               "\n" +
               "# Create non-root user\n" +
               "RUN addgroup -g 1001 -S appgroup && \\\n" +
               "    adduser -u 1001 -S appuser -G appgroup\n" +
               "\n" +
               "# Copy built JAR from builder stage\n" +
               "COPY --from=builder /app/target/*.jar app.jar\n" +
               "\n" +
               "# Change ownership\n" +
               "RUN chown appuser:appgroup app.jar\n" +
               "\n" +
               "USER appuser\n" +
               "\n" +
               "EXPOSE 8080\n" +
               "\n" +
               healthCheck + "\n" +
               "ENTRYPOINT [\"java\", \"-jar\", \"app.jar\"]\n";
    }

    /**
     * Generates a multi-stage Dockerfile for Spring Boot Gradle projects.
     */
    private String generateSpringBootGradleDockerfile(Map<String, String> metadata) {
        boolean hasActuator = "true".equalsIgnoreCase(metadata.getOrDefault("hasActuator", "false"));

        String healthCheck;
        if (hasActuator) {
            healthCheck = "HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \\\n" +
                          "  CMD curl -f http://localhost:8080/actuator/health || exit 1\n";
        } else {
            healthCheck = "HEALTHCHECK --interval=30s --timeout=10s --start-period=40s --retries=3 \\\n" +
                          "  CMD curl -f http://localhost:8080/ || exit 1\n";
        }

        return "# Build stage\n" +
               "FROM gradle:8.5-jdk17 AS builder\n" +
               "WORKDIR /app\n" +
               "COPY build.gradle* settings.gradle* ./\n" +
               "COPY src ./src\n" +
               "RUN gradle clean bootJar --no-daemon\n" +
               "\n" +
               "# Runtime stage\n" +
               "FROM eclipse-temurin:17-jre-alpine\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Install curl for health checks\n" +
               "RUN apk add --no-cache curl\n" +
               "\n" +
               "# Create non-root user\n" +
               "RUN addgroup -g 1001 -S appgroup && \\\n" +
               "    adduser -u 1001 -S appuser -G appgroup\n" +
               "\n" +
               "# Copy built JAR from builder stage\n" +
               "COPY --from=builder /app/build/libs/*.jar app.jar\n" +
               "\n" +
               "# Change ownership\n" +
               "RUN chown appuser:appgroup app.jar\n" +
               "\n" +
               "USER appuser\n" +
               "\n" +
               "EXPOSE 8080\n" +
               "\n" +
               healthCheck + "\n" +
               "ENTRYPOINT [\"java\", \"-jar\", \"app.jar\"]\n";
    }

    /**
     * Generates a Dockerfile for Node.js projects.
     */
    private String generateNodeJsDockerfile(Map<String, String> metadata) {
        String packageManager = metadata.getOrDefault("packageManager", "npm");
        String scriptsRaw = metadata.getOrDefault("scripts.raw", "");
        String startScript = "start";

        // Try to detect the start command
        if (scriptsRaw.contains("\"dev\"") && !scriptsRaw.contains("\"start\"")) {
            startScript = "dev";
        }

        String startCmd;
        if ("yarn".equals(packageManager)) {
            startCmd = "yarn " + startScript;
        } else if ("pnpm".equals(packageManager)) {
            startCmd = "pnpm " + startScript;
        } else {
            startCmd = "npm run " + startScript;
        }

        String yarnLockCopy = "yarn".equals(packageManager) ? "COPY yarn.lock ./\n" : "";
        String pnpmLockCopy = "pnpm".equals(packageManager) ? "COPY pnpm-lock.yaml ./\n" : "";

        // Use npm install as fallback (works without lockfile), npm ci if lockfile exists
        String npmInstallCmd = """
                # Install dependencies
                RUN if [ -f package-lock.json ]; then npm ci; else npm install; fi
                """;

        return "# Build stage\n" +
               "FROM node:20-alpine AS builder\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Copy package files\n" +
               "COPY package*.json ./\n" +
               yarnLockCopy +
               pnpmLockCopy +
               "\n" +
               npmInstallCmd + "\n" +
               "\n" +
               "# Copy source code\n" +
               "COPY . .\n" +
               "\n" +
               "# Build if build script exists\n" +
               "RUN if grep -q '\"build\"' package.json; then npm run build; fi\n" +
               "\n" +
               "# Runtime stage\n" +
               "FROM node:20-alpine\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Create non-root user\n" +
               "RUN addgroup -g 1001 -S appgroup && \\\n" +
               "    adduser -u 1001 -S appuser -G appgroup\n" +
               "\n" +
               "# Copy built app from builder (node_modules + all source)\n" +
               "COPY --from=builder /app/node_modules ./node_modules\n" +
               "COPY --from=builder /app/package*.json ./\n" +
               "COPY --from=builder /app .\n" +
               "\n" +
               "RUN chown -R appuser:appgroup /app\n" +
               "\n" +
               "USER appuser\n" +
               "\n" +
               "EXPOSE 3000\n" +
               "\n" +
               "HEALTHCHECK --interval=30s --timeout=10s --start-period=20s --retries=3 \\\n" +
               "  CMD wget --no-verbose --tries=1 --spider http://localhost:3000/ || exit 1\n" +
               "\n" +
               "CMD [\"sh\", \"-c\", \"" + startCmd + "\"]\n";
    }

    /**
     * Generates a Dockerfile for Python projects.
     */
    private String generatePythonDockerfile(Map<String, String> metadata) {
        String framework = metadata.getOrDefault("framework", "UNKNOWN");
        String entryPoint = metadata.getOrDefault("entryPoint", "main.py");
        boolean hasRequirements = "true".equalsIgnoreCase(metadata.getOrDefault("hasRequirementsTxt", "false"));
        boolean hasPyproject = "true".equalsIgnoreCase(metadata.getOrDefault("hasPyprojectToml", "false"));

        String installDeps = "";
        if (hasPyproject) {
            installDeps = "RUN pip install --no-cache-dir -e .\n";
        } else if (hasRequirements) {
            installDeps = "RUN pip install --no-cache-dir -r requirements.txt\n";
        }

        String runCmd;
        if ("FASTAPI".equals(framework) || "STARLETTE".equals(framework)) {
            runCmd = "uvicorn " + entryPoint.replace(".py", "") + ":app --host 0.0.0.0 --port 8000";
        } else if ("FLASK".equals(framework)) {
            runCmd = "gunicorn --bind 0.0.0.0:8000 " + entryPoint.replace(".py", "") + ":app";
        } else if ("DJANGO".equals(framework)) {
            runCmd = "gunicorn --bind 0.0.0.0:8000 " + entryPoint.replace(".py", "") + ":application";
        } else {
            runCmd = "python " + entryPoint;
        }

        String requirementsCopy = hasRequirements ? "COPY requirements.txt ./\n" : "";
        String pyprojectCopy = hasPyproject ? "COPY pyproject.toml ./\n" : "";
        String readmeCopy = hasPyproject ? "COPY README.md ./ 2>/dev/null || true\n" : "";

        return "FROM python:3.12-slim\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Create non-root user\n" +
               "RUN addgroup -g 1001 -S appgroup && \\\n" +
               "    adduser -u 1001 -S appuser -G appgroup\n" +
               "\n" +
               "# Install system dependencies\n" +
               "RUN apt-get update && apt-get install -y --no-install-recommends \\\n" +
               "    gcc \\\n" +
               "    && rm -rf /var/lib/apt/lists/*\n" +
               "\n" +
               "# Copy dependency files\n" +
               requirementsCopy +
               pyprojectCopy +
               readmeCopy +
               "\n" +
               "# Install Python dependencies\n" +
               installDeps +
               "\n" +
               "# Copy source code\n" +
               "COPY . .\n" +
               "\n" +
               "RUN chown -R appuser:appgroup /app\n" +
               "\n" +
               "USER appuser\n" +
               "\n" +
               "EXPOSE 8000\n" +
               "\n" +
               "HEALTHCHECK --interval=30s --timeout=10s --start-period=20s --retries=3 \\\n" +
               "  CMD wget --no-verbose --tries=1 --spider http://localhost:8000/ || exit 1\n" +
               "\n" +
               "CMD [\"sh\", \"-c\", \"" + runCmd + "\"]\n";
    }

    /**
     * Generates a multi-stage Dockerfile for Go projects.
     */
    private String generateGoDockerfile(Map<String, String> metadata) {
        return "# Build stage\n" +
               "FROM golang:1.22-alpine AS builder\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Install build dependencies\n" +
               "RUN apk add --no-cache git\n" +
               "\n" +
               "# Copy go mod files\n" +
               "COPY go.mod go.sum ./\n" +
               "RUN go mod download\n" +
               "\n" +
               "# Copy source code\n" +
               "COPY . .\n" +
               "\n" +
               "# Build binary\n" +
               "RUN CGO_ENABLED=0 GOOS=linux go build -a -installsuffix cgo -o app .\n" +
               "\n" +
               "# Runtime stage\n" +
               "FROM alpine:3.20\n" +
               "WORKDIR /app\n" +
               "\n" +
               "# Create non-root user\n" +
               "RUN addgroup -g 1001 -S appgroup && \\\n" +
               "    adduser -u 1001 -S appuser -G appgroup\n" +
               "\n" +
               "# Copy binary from builder\n" +
               "COPY --from=builder /app/app .\n" +
               "\n" +
               "RUN chown appuser:appgroup app\n" +
               "\n" +
               "USER appuser\n" +
               "\n" +
               "EXPOSE 8080\n" +
               "\n" +
               "HEALTHCHECK --interval=30s --timeout=10s --start-period=10s --retries=3 \\\n" +
               "  CMD wget --no-verbose --tries=1 --spider http://localhost:8080/ || exit 1\n" +
               "\n" +
               "ENTRYPOINT [\"./app\"]\n";
    }
}