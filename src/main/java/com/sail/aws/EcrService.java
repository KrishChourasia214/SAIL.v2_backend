package com.sail.aws;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.*;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

@Service
public class EcrService {

    private final EcrClient ecrClient;
    private final String region;

    public EcrService(EcrClient ecrClient, @Value("${aws.region}") String region) {
        this.ecrClient = ecrClient;
        this.region = region;
    }

    /**
     * Creates an ECR repository for the project if it doesn't exist.
     */
    public String createRepository(String projectId) {
        String repoName = "sail-" + projectId.toLowerCase().replace("_", "-");

        try {
            // Check if repository already exists
            DescribeRepositoriesResponse describeResponse = ecrClient.describeRepositories(
                    DescribeRepositoriesRequest.builder()
                            .repositoryNames(repoName)
                            .build()
            );

            if (!describeResponse.repositories().isEmpty()) {
                System.out.println("ECR repository already exists: " + repoName);
                return describeResponse.repositories().get(0).repositoryUri();
            }
        } catch (RepositoryNotFoundException ignored) {
            // Repository doesn't exist, create it
        } catch (Exception e) {
            System.err.println("Error checking ECR repository: " + e.getMessage());
        }

        try {
            CreateRepositoryResponse response = ecrClient.createRepository(
                    CreateRepositoryRequest.builder()
                            .repositoryName(repoName)
                            .imageScanningConfiguration(ImageScanningConfiguration.builder()
                                    .scanOnPush(true)
                                    .build())
                            .imageTagMutability(ImageTagMutability.MUTABLE)
                            .build()
            );

            String repositoryUri = response.repository().repositoryUri();
            System.out.println("Created ECR repository: " + repositoryUri);
            return repositoryUri;

        } catch (Exception e) {
            throw new RuntimeException("Failed to create ECR repository: " + e.getMessage(), e);
        }
    }

    /**
     * Gets ECR login password for Docker authentication.
     */
    public String getLoginPassword() {
        try {
            GetAuthorizationTokenResponse response = ecrClient.getAuthorizationToken(
                    GetAuthorizationTokenRequest.builder().build()
            );

            AuthorizationData authData = response.authorizationData().get(0);
            String token = authData.authorizationToken();
            byte[] decoded = Base64.getDecoder().decode(token);
            String credentials = new String(decoded, StandardCharsets.UTF_8);
            // Format: AWS:password
            return credentials.split(":")[1];

        } catch (Exception e) {
            throw new RuntimeException("Failed to get ECR authorization token: " + e.getMessage(), e);
        }
    }

    /**
     * Builds and pushes Docker image to ECR.
     * Returns the full image URI with tag.
     */
    public String buildAndPushImage(String projectRoot, String repositoryUri, String projectId) {
        String imageTag = "latest";
        String fullImageUri = repositoryUri + ":" + imageTag;

        try {
            // 1. Docker login
            String password = getLoginPassword();
            String registry = repositoryUri.split("/")[0]; // e.g., 123456789.dkr.ecr.region.amazonaws.com

            System.out.println("Logging into ECR: " + registry);
            runCommandWithInput(password, "docker", "login", "--username", "AWS", "--password-stdin", registry);

            // 2. Build Docker image
            System.out.println("Building Docker image: " + fullImageUri);
            runCommand("docker", "build", "-t", fullImageUri, projectRoot);

            // 3. Push Docker image
            System.out.println("Pushing Docker image to ECR: " + fullImageUri);
            runCommand("docker", "push", fullImageUri);

            System.out.println("Successfully pushed image: " + fullImageUri);
            return fullImageUri;

        } catch (Exception e) {
            throw new RuntimeException("Failed to build and push Docker image: " + e.getMessage(), e);
        }
    }

    /**
     * Deletes the ECR repository and all images (for rollback).
     */
    public void deleteRepository(String projectId) {
        String repoName = "sail-" + projectId.toLowerCase().replace("_", "-");

        try {
            // Force delete - removes all images first
            ecrClient.deleteRepository(DeleteRepositoryRequest.builder()
                    .repositoryName(repoName)
                    .force(true)
                    .build());

            System.out.println("Deleted ECR repository: " + repoName);
        } catch (RepositoryNotFoundException ignored) {
            // Already deleted
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete ECR repository " + repoName + ": " + e.getMessage());
        }
    }

    /**
     * Lists images in the repository.
     */
    public List<ImageDetail> listImages(String projectId) {
        String repoName = "sail-" + projectId.toLowerCase().replace("_", "-");

        try {
            DescribeImagesResponse response = ecrClient.describeImages(
                    DescribeImagesRequest.builder()
                            .repositoryName(repoName)
                            .build()
            );
            return response.imageDetails();
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Runs a shell command and throws exception on failure.
     */
    private void runCommand(String... command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

        Process process = pb.start();

        // Read output
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("[Docker] " + line);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command failed with exit code " + exitCode + ": " + String.join(" ", command));
        }
    }

    /**
     * Runs a shell command with stdin input (for docker login --password-stdin).
     */
    private void runCommandWithInput(String input, String... command) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(true);

        Process process = pb.start();

        // Write input to stdin
        if (input != null) {
            try (var writer = new java.io.OutputStreamWriter(process.getOutputStream())) {
                writer.write(input);
                writer.flush();
            }
        }

        // Read output
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("[Docker] " + line);
            }
        }

        int exitCode = process.waitFor();
        if (exitCode != 0) {
            throw new RuntimeException("Command failed with exit code " + exitCode + ": " + String.join(" ", command));
        }
    }
}