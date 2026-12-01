package com.sail.service;

import com.sail.aws.EcrService;
import com.sail.aws.EcsService;
import com.sail.dto.DeployResult;
import com.sail.model.ProjectInfo;
import com.sail.repository.ProjectInfoRepository;
import com.sail.service.RollbackService.DeploymentTracker;
import com.sail.service.ScanService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;

/**
 * Orchestrates the full containerized deployment pipeline:
 * 1. Generate Dockerfile (if not present)
 * 2. Create ECR repository
 * 3. Build and push Docker image to ECR
 * 4. Create/get ECS cluster
 * 5. Register ECS task definition
 * 6. Create ECS service with ALB integration
 * 7. Wait for service to reach STEADY_STATE
 */
@Service
public class ContainerizedDeployService {

    private final DockerfileGeneratorService dockerfileGeneratorService;
    private final EcrService ecrService;
    private final EcsService ecsService;
    private final ProjectInfoRepository projectInfoRepository;
    private final RollbackService rollbackService;
    private final ScanService scanService;
    private final ElasticLoadBalancingV2Client elbv2Client;
    private final String region;
    private final String clusterName;
    private final String vpcId;
    private final String subnetIds;
    private final String albSecurityGroupId;
    private final String ecsSecurityGroupId;
    private final String targetGroupArn;
    private final String albName;
    private final int defaultCpu;
    private final int defaultMemory;
    private final int desiredCount;

    public ContainerizedDeployService(DockerfileGeneratorService dockerfileGeneratorService,
                                      EcrService ecrService,
                                      EcsService ecsService,
                                      ProjectInfoRepository projectInfoRepository,
                                      RollbackService rollbackService,
                                      ScanService scanService,
                                      ElasticLoadBalancingV2Client elbv2Client,
                                      @Value("${aws.region}") String region,
                                      @Value("${sail.ecs.cluster.name:sail-cluster}") String clusterName,
                                      @Value("${sail.vpc.id}") String vpcId,
                                      @Value("${sail.vpc.subnets}") String subnetIds,
                                      @Value("${sail.sg.alb}") String albSecurityGroupId,
                                      @Value("${sail.sg.ecs}") String ecsSecurityGroupId,
                                      @Value("${sail.alb.target.group.arn}") String targetGroupArn,
                                      @Value("${sail.alb.name:sail-alb}") String albName,
                                      @Value("${sail.ecs.default.cpu:256}") int defaultCpu,
                                      @Value("${sail.ecs.default.memory:512}") int defaultMemory,
                                      @Value("${sail.ecs.desired.count:1}") int desiredCount) {
        this.dockerfileGeneratorService = dockerfileGeneratorService;
        this.ecrService = ecrService;
        this.ecsService = ecsService;
        this.projectInfoRepository = projectInfoRepository;
        this.rollbackService = rollbackService;
        this.scanService = scanService;
        this.elbv2Client = elbv2Client;
        this.region = region;
        this.clusterName = clusterName;
        this.vpcId = vpcId;
        this.subnetIds = subnetIds;
        this.albSecurityGroupId = albSecurityGroupId;
        this.ecsSecurityGroupId = ecsSecurityGroupId;
        this.targetGroupArn = targetGroupArn;
        this.albName = albName;
        this.defaultCpu = defaultCpu;
        this.defaultMemory = defaultMemory;
        this.desiredCount = desiredCount;
    }

    public DeployResult deployContainerized(String projectId, Map<String, String> envVars) {
        DeployResult result = new DeployResult();
        DeploymentTracker tracker = rollbackService.startTracking(projectId);
        ProjectInfo projectInfo = null;

        try {
            System.out.println("=== CONTAINERIZED DEPLOY START ===");
            System.out.println("Project ID: " + projectId);
            System.out.println("Env vars: " + envVars);

            projectInfo = projectInfoRepository.findById(projectId)
                    .orElseThrow(() -> new RuntimeException("Project not found: " + projectId));
            System.out.println("Found project: " + projectInfo.getFileName() + ", type: " + projectInfo.getProjectType());

            // Auto-scan if project type not set (e.g., deploy called directly without scan)
            if (projectInfo.getProjectType() == null) {
                System.out.println("Project type not set, running scan first...");
                scanService.scanProject(projectId);
                // Reload project info after scan
                projectInfo = projectInfoRepository.findById(projectId)
                        .orElseThrow(() -> new RuntimeException("Project not found after scan: " + projectId));
            }

            String projectType = projectInfo.getProjectType();
            // Support all containerizable frameworks
            if (!List.of("SPRINGBOOT_MAVEN", "SPRINGBOOT_GRADLE", "NODEJS", "PYTHON", "GOLANG").contains(projectType)) {
                throw new RuntimeException("Project type not supported for containerized deployment: " + projectType);
            }
            result.setDeploymentType("CONTAINERIZED_" + projectType);

            String projectPath = projectInfo.getExtractedPath();

            // Step 1: Generate Dockerfile if needed
            Map<String, String> metadata = projectInfo.getMetadata() != null ? projectInfo.getMetadata() : new HashMap<>();
            String dockerfilePath = dockerfileGeneratorService.generateDockerfile(
                    projectPath, projectType, null, metadata);
            tracker.track("DOCKERFILE", dockerfilePath);

            // Step 2: Create ECR repository
            String repositoryUri = ecrService.createRepository(projectId);
            tracker.track("ECR_REPOSITORY", repositoryUri);

            // Step 3: Build and push Docker image to ECR
            String imageUri = ecrService.buildAndPushImage(projectPath, repositoryUri, projectId);
            tracker.track("ECR_IMAGE", imageUri);

            // Step 4: Create or get ECS cluster
            String clusterArn = ecsService.createOrGetCluster();
            tracker.track("ECS_CLUSTER", clusterArn);

            // Step 5: Prepare environment variables for container
            List<KeyValuePair> containerEnvVars =
                    buildContainerEnvVars(envVars, metadata);

            // Determine container port based on framework
            int containerPort = getContainerPort(projectType);
            String logGroupName = "/ecs/sail-" + projectId.toLowerCase().replace("_", "-");

            // Step 6: Register task definition
            String taskDefinitionArn = ecsService.registerTaskDefinition(
                    projectId,
                    imageUri,
                    defaultCpu,
                    defaultMemory,
                    containerEnvVars,
                    logGroupName,
                    String.valueOf(containerPort),
                    projectType
            );
            tracker.track("ECS_TASK_DEFINITION", taskDefinitionArn);

            // Step 7: Parse subnets
            String[] subnetArray = subnetIds.split(",");
            if (subnetArray.length < 2) {
                throw new RuntimeException("At least 2 subnets required for ECS service (got: " + subnetIds + ")");
            }
            String subnetId1 = subnetArray[0].trim();
            String subnetId2 = subnetArray[1].trim();

            // Step 8: Create ECS service with ALB integration
            String serviceName = "sail-" + projectId.toLowerCase().replace("_", "-");
            String serviceArn = ecsService.createService(
                    projectId,
                    clusterArn,
                    taskDefinitionArn,
                    targetGroupArn,
                    subnetId1,
                    subnetId2,
                    ecsSecurityGroupId,
                    desiredCount,
                    getContainerPort(projectType)
            );
            tracker.track("ECS_SERVICE", serviceArn);

            // Step 9: Wait for service to reach STEADY_STATE (increased to 20 min for first deployment)
            ecsService.waitForServiceSteadyState(clusterArn, serviceName, 20);

            // Step 10: Get ALB DNS name
            String albDnsName = getAlbDnsName();
            String albUrl = "http://" + albDnsName;

            // Update project status & persist ledger
            projectInfo.setStatus("DEPLOYED");
            projectInfoRepository.save(projectInfo);
            tracker.persistOnSuccess();

            // Fill result
            result.setUrl(albUrl);
            result.setApiUrl(albUrl);
            result.setRegion(region);
            result.setStatus("SUCCESS");
            return result;

        } catch (Exception e) {
            System.err.println("=== CONTAINERIZED DEPLOY ERROR ===");
            e.printStackTrace();
            String rollbackSummary = tracker.rollbackAll();
            if (projectInfo != null) {
                projectInfo.setStatus("FAILED");
                projectInfoRepository.save(projectInfo);
            }
            result.setStatus("FAILED");
            result.setErrorMessage(e.getMessage() != null ? e.getMessage() : e.toString());
            result.setRollbackSummary(rollbackSummary);
            return result;
        }
    }

    /**
     * Builds environment variables for the container, merging user-provided and auto-detected ones.
     */
    private List<KeyValuePair> buildContainerEnvVars(
            Map<String, String> userEnvVars, Map<String, String> metadata) {

        Map<String, String> merged = new HashMap<>();

        // Add user-provided env vars
        if (userEnvVars != null) {
            merged.putAll(userEnvVars);
        }

        // Add auto-detected from application.properties, .env, etc.
        // This would be similar to SpringDeployService.extractEnvironmentVariables
        // but adapted for container environment

        return merged.entrySet().stream()
                .map(entry -> KeyValuePair.builder()
                        .name(entry.getKey())
                        .value(entry.getValue())
                        .build())
                .toList();
    }

    /**
     * Determines the container port based on framework.
     */
    private int getContainerPort(String framework) {
        return switch (framework) {
            case "SPRINGBOOT_MAVEN", "SPRINGBOOT_GRADLE", "GOLANG" -> 8080;
            case "NODEJS" -> 3000;
            case "PYTHON" -> 8000;
            default -> 8080;
        };
    }

    /**
     * Gets the ALB DNS name from AWS.
     */
    private String getAlbDnsName() {
        try {
            DescribeLoadBalancersResponse response = elbv2Client.describeLoadBalancers(
                    DescribeLoadBalancersRequest.builder()
                            .names(albName)
                            .build()
            );
            if (!response.loadBalancers().isEmpty()) {
                String dnsName = response.loadBalancers().get(0).dnsName();
                System.out.println("Found ALB DNS name: " + dnsName);
                return dnsName;
            }
            throw new RuntimeException("ALB not found: " + albName);
        } catch (Exception e) {
            throw new RuntimeException("Failed to get ALB DNS name: " + e.getMessage(), e);
        }
    }
}