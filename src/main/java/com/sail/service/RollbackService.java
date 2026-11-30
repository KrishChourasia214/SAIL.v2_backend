package com.sail.service;

import com.sail.aws.ApiGatewayService;
import com.sail.aws.CloudFrontService;
import com.sail.aws.EcrService;
import com.sail.aws.EcsService;
import com.sail.aws.LambdaCodeStorageService;
import com.sail.aws.LambdaService;
import com.sail.aws.S3Service;
import com.sail.model.ResourceLedger;
import com.sail.repository.ResourceLedgerRepository;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Tracks AWS resources created during a deployment and cleans them up
 * in reverse order if any step fails, preventing orphaned cloud resources.
 */
@Service
public class RollbackService {

    public static final String TYPE_S3_BUCKET = "S3_BUCKET";
    public static final String TYPE_S3_CODE_OBJECT = "S3_CODE_OBJECT";
    public static final String TYPE_CLOUDFRONT_OAC = "CLOUDFRONT_OAC";
    public static final String TYPE_CLOUDFRONT_DISTRIBUTION = "CLOUDFRONT_DISTRIBUTION";
    public static final String TYPE_LAMBDA_FUNCTION = "LAMBDA_FUNCTION";
    public static final String TYPE_API_GATEWAY = "API_GATEWAY";
    public static final String TYPE_ECR_REPOSITORY = "ECR_REPOSITORY";
    public static final String TYPE_DOCKERFILE = "DOCKERFILE";
    public static final String TYPE_ECS_CLUSTER = "ECS_CLUSTER";
    public static final String TYPE_ECS_TASK_DEFINITION = "ECS_TASK_DEFINITION";
    public static final String TYPE_ECS_SERVICE = "ECS_SERVICE";
    public static final String TYPE_ECR_IMAGE = "ECR_IMAGE";

    private final S3Service s3Service;
    private final CloudFrontService cloudFrontService;
    private final LambdaService lambdaService;
    private final ApiGatewayService apiGatewayService;
    private final LambdaCodeStorageService codeStorageService;
    private final EcrService ecrService;
    private final EcsService ecsService;
    private final ResourceLedgerRepository ledgerRepository;

    public RollbackService(S3Service s3Service,
                           CloudFrontService cloudFrontService,
                           LambdaService lambdaService,
                           ApiGatewayService apiGatewayService,
                           LambdaCodeStorageService codeStorageService,
                           EcrService ecrService,
                           EcsService ecsService,
                           ResourceLedgerRepository ledgerRepository) {
        this.s3Service = s3Service;
        this.cloudFrontService = cloudFrontService;
        this.lambdaService = lambdaService;
        this.apiGatewayService = apiGatewayService;
        this.codeStorageService = codeStorageService;
        this.ecrService = ecrService;
        this.ecsService = ecsService;
        this.ledgerRepository = ledgerRepository;
    }

    public DeploymentTracker startTracking(String projectId) {
        return new DeploymentTracker(projectId);
    }

    public class DeploymentTracker {
        private final String projectId;
        private final List<ResourceLedger> entries = new ArrayList<>();

        private DeploymentTracker(String projectId) {
            this.projectId = projectId;
        }

        public void track(String resourceType, String resourceId) {
            track(resourceType, resourceId, null);
        }

        public void track(String resourceType, String resourceId, String metadata) {
            ResourceLedger entry = new ResourceLedger();
            entry.setProjectId(projectId);
            entry.setStepOrder(entries.size() + 1);
            entry.setResourceType(resourceType);
            entry.setResourceId(resourceId);
            entry.setMetadata(metadata);
            entry.setStatus("CREATED");
            entries.add(entry);
        }

        public void persistOnSuccess() {
            if (!entries.isEmpty()) {
                ledgerRepository.saveAll(entries);
            }
        }

        /**
         * Rolls back all tracked resources in reverse creation order.
         * Returns a human-readable summary of cleanup results.
         */
        public String rollbackAll() {
            if (entries.isEmpty()) {
                return "No AWS resources required cleanup.";
            }

            List<ResourceLedger> reversed = new ArrayList<>(entries);
            Collections.reverse(reversed);

            List<String> summary = new ArrayList<>();
            for (ResourceLedger entry : reversed) {
                try {
                    deleteResource(entry);
                    entry.setStatus("ROLLED_BACK");
                    summary.add("Cleaned up " + entry.getResourceType() + ": " + entry.getResourceId());
                } catch (Exception ex) {
                    entry.setStatus("ROLLBACK_FAILED");
                    summary.add("Failed to clean up " + entry.getResourceType() + " (" + entry.getResourceId() + "): " + ex.getMessage());
                }
            }

            ledgerRepository.saveAll(entries);
            return String.join("; ", summary);
        }
    }

    private void deleteResource(ResourceLedger entry) {
        switch (entry.getResourceType()) {
            case TYPE_S3_BUCKET -> s3Service.deleteBucketAndContents(entry.getResourceId());
            case TYPE_S3_CODE_OBJECT -> codeStorageService.deleteCodeObject(entry.getResourceId());
            case TYPE_CLOUDFRONT_DISTRIBUTION -> cloudFrontService.deleteDistribution(entry.getResourceId());
            case TYPE_CLOUDFRONT_OAC -> cloudFrontService.deleteOriginAccessControl(entry.getResourceId());
            case TYPE_LAMBDA_FUNCTION -> lambdaService.deleteFunction(entry.getResourceId());
            case TYPE_API_GATEWAY -> apiGatewayService.deleteRestApi(entry.getResourceId());
            case TYPE_ECR_REPOSITORY -> ecrService.deleteRepository(entry.getResourceId());
            case TYPE_DOCKERFILE -> deleteDockerfile(entry.getResourceId());
            case TYPE_ECS_CLUSTER -> deleteEcsCluster(entry.getResourceId());
            case TYPE_ECS_TASK_DEFINITION -> deleteEcsTaskDefinition(entry.getResourceId());
            case TYPE_ECS_SERVICE -> deleteEcsService(entry.getResourceId());
            case TYPE_ECR_IMAGE -> deleteEcrImage(entry.getResourceId());
            default -> throw new IllegalArgumentException("Unknown resource type: " + entry.getResourceType());
        }
    }

    private void deleteDockerfile(String dockerfilePath) {
        try {
            java.nio.file.Files.deleteIfExists(java.nio.file.Paths.get(dockerfilePath));
            System.out.println("Deleted Dockerfile: " + dockerfilePath);
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete Dockerfile " + dockerfilePath + ": " + e.getMessage());
        }
    }

    private void deleteEcsCluster(String clusterArn) {
        try {
            ecsService.deleteCluster(clusterArn);
            System.out.println("Deleted ECS cluster: " + clusterArn);
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete ECS cluster " + clusterArn + ": " + e.getMessage());
        }
    }

    private void deleteEcsTaskDefinition(String taskDefinitionArn) {
        try {
            ecsService.deregisterTaskDefinition(taskDefinitionArn);
            System.out.println("Deregistered ECS task definition: " + taskDefinitionArn);
        } catch (Exception e) {
            System.err.println("Warning: Failed to deregister ECS task definition " + taskDefinitionArn + ": " + e.getMessage());
        }
    }

    private void deleteEcsService(String serviceArn) {
        try {
            // Extract cluster name from service ARN
            String clusterName = extractClusterFromServiceArn(serviceArn);
            String serviceName = extractServiceNameFromArn(serviceArn);
            ecsService.deleteService(clusterName, serviceName);
            System.out.println("Deleted ECS service: " + serviceArn);
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete ECS service " + serviceArn + ": " + e.getMessage());
        }
    }

    private void deleteEcrImage(String imageUri) {
        // ECR images are deleted when repository is force-deleted, so this is a no-op
        System.out.println("ECR image cleanup handled by repository deletion: " + imageUri);
    }

    private String extractClusterFromServiceArn(String serviceArn) {
        // arn:aws:ecs:region:account:service/cluster-name/service-name
        String[] parts = serviceArn.split("/");
        if (parts.length >= 2) {
            return parts[1];
        }
        return "sail-cluster"; // fallback
    }

    private String extractServiceNameFromArn(String serviceArn) {
        String[] parts = serviceArn.split("/");
        if (parts.length >= 3) {
            return parts[2];
        }
        return serviceArn;
    }
}
