package com.sail.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.util.List;
import java.util.Map;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class ScanResult {
    private String projectType; // STATIC, SPRINGBOOT_MAVEN, SPRINGBOOT_GRADLE, NODEJS, PYTHON, GOLANG
    private String framework;   // Specific framework: MAVEN, GRADLE, NODEJS, PYTHON, GOLANG, STATIC
    private String buildTool;   // MAVEN, GRADLE, NPM, PIP, GO_MODULES
    private String entryFile; // For static: index.html
    private String mainClass; // For Spring Boot: main application class
    private List<String> endpoints; // For Spring Boot: API endpoints
    private Integer htmlFiles; // For static
    private Integer jsFiles; // For static
    private Integer cssFiles; // For static
    private String rootFolder; // Root folder path
    private Map<String, Object> metadata; // Additional detected info (db type, package manager, etc.)
    private List<DeploymentWarning> warnings; // Deployment compatibility warnings

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DeploymentWarning {
        private String code;        // e.g., "SQLITE_IN_LAMBDA", "MISSING_ENV_VAR"
        private String severity;    // "ERROR", "WARNING", "INFO"
        private String message;     // Human-readable description
        private String fixHint;     // Suggested action for user
        private String configKey;   // Related config key (e.g., "HF_API_KEY", "spring.datasource.url")
    }
}

