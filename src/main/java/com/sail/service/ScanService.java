package com.sail.service;

import com.sail.dto.ScanResult;
import com.sail.model.ProjectInfo;
import com.sail.repository.ProjectInfoRepository;
import com.sail.utils.EndpointScanner;
import com.sail.utils.ProjectDetector;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@Service
public class ScanService {

    private final ProjectDetector projectDetector;
    private final EndpointScanner endpointScanner;
    private final ProjectInfoRepository projectInfoRepository;

    public ScanService(ProjectDetector projectDetector,
                       EndpointScanner endpointScanner,
                       ProjectInfoRepository projectInfoRepository) {
        this.projectDetector = projectDetector;
        this.endpointScanner = endpointScanner;
        this.projectInfoRepository = projectInfoRepository;
    }

    public ScanResult scanProject(String projectId) throws IOException {
        ProjectInfo projectInfo = projectInfoRepository.findById(projectId)
                .orElseThrow(() -> new RuntimeException("Project not found: " + projectId));

        String extractedPath = projectInfo.getExtractedPath();

        // 1. Detect project with full framework details
        ProjectDetector.DetectionResult detection = projectDetector.detectProject(extractedPath);

        // 2. Build scan result
        ScanResult result = new ScanResult();
        result.setProjectType(detection.getFramework().getValue());
        result.setFramework(detection.getFramework().name());
        result.setBuildTool(detection.getBuildTool().name());
        result.setRootFolder(detection.getRootFolder());
        result.setMetadata(detection.getMetadata());

        // 3. Convert warnings from DetectionResult to ScanResult
        if (detection.getWarnings() != null && !detection.getWarnings().isEmpty()) {
            List<ScanResult.DeploymentWarning> scanWarnings = new ArrayList<>();
            for (ProjectDetector.DeploymentWarning dw : detection.getWarnings()) {
                scanWarnings.add(new ScanResult.DeploymentWarning(
                    dw.getCode(),
                    dw.getSeverity(),
                    dw.getMessage(),
                    dw.getFixHint(),
                    dw.getConfigKey()
                ));
            }
            result.setWarnings(scanWarnings);
        }

        // 4. Framework-specific scanning
        String framework = detection.getFramework().name();
        String rootFolder = detection.getRootFolder();

        switch (framework) {
            case "STATIC":
                scanStaticProject(rootFolder, result);
                break;
            case "SPRINGBOOT_MAVEN":
            case "SPRINGBOOT_GRADLE":
                scanSpringBootProject(rootFolder, result);
                break;
            case "NODEJS":
                scanNodeJsProject(rootFolder, result, detection.getMetadata());
                break;
            case "PYTHON":
                scanPythonProject(rootFolder, result, detection.getMetadata());
                break;
            case "GOLANG":
                scanGoProject(rootFolder, result, detection.getMetadata());
                break;
            default:
                // Unknown - minimal scan
                break;
        }

        // Update project info
        projectInfo.setExtractedPath(rootFolder);
        projectInfo.setProjectType(detection.getFramework().getValue());
        projectInfo.setStatus("SCANNED");

        // Save metadata from detection (convert Map<String, Object> to Map<String, String>)
        if (detection.getMetadata() != null) {
            Map<String, String> stringMetadata = new HashMap<>();
            detection.getMetadata().forEach((k, v) -> stringMetadata.put(k, String.valueOf(v)));
            projectInfo.setMetadata(stringMetadata);
        }

        projectInfoRepository.save(projectInfo);

        return result;
    }

    private void scanStaticProject(String extractedPath, ScanResult result) throws IOException {
        Path projectPath = Paths.get(extractedPath);

        // Find index.html
        String entryFile = findIndexHtml(projectPath);
        result.setEntryFile(entryFile != null ? entryFile : "index.html");

        // Count files
        int htmlCount = countFilesByExtension(projectPath, ".html");
        int jsCount = countFilesByExtension(projectPath, ".js");
        int cssCount = countFilesByExtension(projectPath, ".css");

        result.setHtmlFiles(htmlCount);
        result.setJsFiles(jsCount);
        result.setCssFiles(cssCount);
    }

    private void scanSpringBootProject(String extractedPath, ScanResult result) throws IOException {
        // Find main class
        String mainClass = endpointScanner.findMainClass(extractedPath);
        result.setMainClass(mainClass);

        // Scan endpoints
        List<String> endpoints = endpointScanner.scanEndpoints(extractedPath);
        result.setEndpoints(endpoints);
    }

    private void scanNodeJsProject(String extractedPath, ScanResult result, Map<String, Object> metadata) throws IOException {
        Path projectPath = Paths.get(extractedPath);

        // Detect entry point from package.json scripts
        String entryPoint = detectNodeEntryPoint(projectPath, metadata);
        result.setEntryFile(entryPoint);

        // Count source files
        int jsCount = countFilesByExtension(projectPath, ".js");
        int tsCount = countFilesByExtension(projectPath, ".ts");
        int jsonCount = countFilesByExtension(projectPath, ".json");

        result.setJsFiles(jsCount + tsCount);
        result.setHtmlFiles(0);
        result.setCssFiles(countFilesByExtension(projectPath, ".css"));

        // Add metadata
        if (result.getMetadata() == null) {
            result.setMetadata(new java.util.HashMap<>());
        }
        result.getMetadata().put("entryPoint", entryPoint);
        result.getMetadata().put("typescriptFiles", tsCount);
    }

    private void scanPythonProject(String extractedPath, ScanResult result, Map<String, Object> metadata) throws IOException {
        Path projectPath = Paths.get(extractedPath);

        String entryPoint = (String) metadata.getOrDefault("entryPoint", "main.py");
        result.setEntryFile(entryPoint);

        int pyCount = countFilesByExtension(projectPath, ".py");
        result.setJsFiles(pyCount);
        result.setHtmlFiles(0);
        result.setCssFiles(0);

        if (result.getMetadata() == null) {
            result.setMetadata(new java.util.HashMap<>());
        }
        result.getMetadata().put("pythonFiles", pyCount);
        result.getMetadata().put("framework", metadata.get("framework"));
    }

    private void scanGoProject(String extractedPath, ScanResult result, Map<String, Object> metadata) throws IOException {
        Path projectPath = Paths.get(extractedPath);

        String entryPoint = (String) metadata.getOrDefault("entryPoint", "main.go");
        result.setEntryFile(entryPoint);

        int goCount = countFilesByExtension(projectPath, ".go");
        result.setJsFiles(goCount);
        result.setHtmlFiles(0);
        result.setCssFiles(0);

        if (result.getMetadata() == null) {
            result.setMetadata(new java.util.HashMap<>());
        }
        result.getMetadata().put("goFiles", goCount);
        result.getMetadata().put("moduleName", metadata.get("moduleName"));
    }

    private String detectNodeEntryPoint(Path projectPath, Map<String, Object> metadata) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> scripts = (Map<String, Object>) metadata.get("scripts");
            if (scripts != null && scripts.containsKey("raw")) {
                String scriptsRaw = (String) scripts.get("raw");
                // Look for start script
                if (scriptsRaw.contains("\"start\"")) {
                    int startIdx = scriptsRaw.indexOf("\"start\"");
                    int colonIdx = scriptsRaw.indexOf(":", startIdx);
                    int quoteIdx = scriptsRaw.indexOf("\"", colonIdx + 1);
                    int endQuoteIdx = scriptsRaw.indexOf("\"", quoteIdx + 1);
                    if (quoteIdx > 0 && endQuoteIdx > quoteIdx) {
                        return scriptsRaw.substring(quoteIdx + 1, endQuoteIdx).split(" ")[0];
                    }
                }
            }
        } catch (Exception ignored) {}

        // Fallback: check for common entry files
        String[] candidates = {"index.js", "server.js", "app.js", "main.js", "index.ts", "server.ts", "app.ts"};
        for (String candidate : candidates) {
            if (Files.exists(projectPath.resolve(candidate))) {
                return candidate;
            }
        }
        return "index.js";
    }

    private String findIndexHtml(Path projectPath) throws IOException {
        try (Stream<Path> paths = Files.walk(projectPath)) {
            return paths.filter(p -> p.getFileName().toString().equals("index.html"))
                    .map(p -> projectPath.relativize(p).toString())
                    .findFirst()
                    .orElse(null);
        }
    }

    private int countFilesByExtension(Path projectPath, String extension) throws IOException {
        try (Stream<Path> paths = Files.walk(projectPath)) {
            return (int) paths.filter(Files::isRegularFile)
                    .filter(p -> p.toString().toLowerCase().endsWith(extension))
                    .count();
        }
    }
}