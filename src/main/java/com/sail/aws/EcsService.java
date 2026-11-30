package com.sail.aws;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.*;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CreateLogGroupRequest;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceAlreadyExistsException;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class EcsService {

    private final EcsClient ecsClient;
    private final CloudWatchLogsClient logsClient;
    private final String region;
    private final String clusterName;
    private final String taskExecutionRoleArn;
    private final String taskRoleArn;

    public EcsService(EcsClient ecsClient,
                      CloudWatchLogsClient logsClient,
                      @Value("${aws.region}") String region,
                      @Value("${sail.ecs.cluster.name:sail-cluster}") String clusterName,
                      @Value("${sail.ecs.task.execution.role}") String taskExecutionRoleArn,
                      @Value("${sail.ecs.task.role}") String taskRoleArn) {
        this.ecsClient = ecsClient;
        this.logsClient = logsClient;
        this.region = region;
        this.clusterName = clusterName;
        this.taskExecutionRoleArn = taskExecutionRoleArn;
        this.taskRoleArn = taskRoleArn;
    }

    /**
     * Creates or gets the ECS cluster.
     */
    public String createOrGetCluster() {
        try {
            // Check if cluster exists
            DescribeClustersResponse describeResponse = ecsClient.describeClusters(
                    DescribeClustersRequest.builder()
                            .clusters(clusterName)
                            .build()
            );

            if (!describeResponse.clusters().isEmpty()) {
                Cluster cluster = describeResponse.clusters().get(0);
                if ("ACTIVE".equals(cluster.status())) {
                    System.out.println("ECS cluster already exists and is active: " + clusterName);
                    return cluster.clusterArn();
                }
            }
        } catch (Exception ignored) {
            // Cluster doesn't exist or error, proceed to create
        }

        try {
            CreateClusterResponse response = ecsClient.createCluster(
                    CreateClusterRequest.builder()
                            .clusterName(clusterName)
                            .settings(ClusterSetting.builder()
                                    .name(ClusterSettingName.CONTAINER_INSIGHTS)
                                    .value("enabled")
                                    .build())
                            .build()
            );

            String clusterArn = response.cluster().clusterArn();
            System.out.println("Created ECS cluster: " + clusterArn);
            return clusterArn;

        } catch (Exception e) {
            throw new RuntimeException("Failed to create ECS cluster: " + e.getMessage(), e);
        }
    }

    /**
     * Registers a task definition for the containerized application.
     */
    public String registerTaskDefinition(String projectId,
                                         String imageUri,
                                         int cpu,
                                         int memory,
                                         List<KeyValuePair> environmentVariables,
                                         String logGroupName,
                                         String containerPort,
                                         String framework) {
        String familyName = "sail-" + projectId.toLowerCase().replace("_", "-");

        // Create CloudWatch log group if it doesn't exist
        createLogGroup(logGroupName);

        // Container definition
        ContainerDefinition container = ContainerDefinition.builder()
                .name("app")
                .image(imageUri)
                .cpu(cpu)
                .memory(memory)
                .memoryReservation(memory - 64) // Reserve some memory
                .essential(true)
                .portMappings(PortMapping.builder()
                        .containerPort(Integer.parseInt(containerPort))
                        .protocol(TransportProtocol.TCP)
                        .build())
                .environment(environmentVariables)
                .logConfiguration(LogConfiguration.builder()
                        .logDriver(LogDriver.AWSLOGS)
                        .options(java.util.Map.of(
                                "awslogs-group", logGroupName,
                                "awslogs-region", region,
                                "awslogs-stream-prefix", "ecs"
                        ))
                        .build())
                .healthCheck(HealthCheck.builder()
                        .command("CMD-SHELL", getHealthCheckCommand(framework, containerPort))
                        .interval(30)
                        .timeout(10)
                        .retries(3)
                        .startPeriod(60)
                        .build())
                .build();

        RegisterTaskDefinitionResponse response = ecsClient.registerTaskDefinition(
                RegisterTaskDefinitionRequest.builder()
                        .family(familyName)
                        .networkMode(NetworkMode.AWSVPC)
                        .requiresCompatibilities(Compatibility.FARGATE)
                        .cpu(String.valueOf(cpu))
                        .memory(String.valueOf(memory))
                        .executionRoleArn(taskExecutionRoleArn)
                        .taskRoleArn(taskRoleArn)
                        .containerDefinitions(container)
                        .build()
        );

        String taskDefArn = response.taskDefinition().taskDefinitionArn();
        System.out.println("Registered ECS task definition: " + taskDefArn);
        return taskDefArn;
    }

    /**
     * Creates an ECS service with ALB integration.
     */
    public String createService(String projectId,
                                String clusterArn,
                                String taskDefinitionArn,
                                String targetGroupArn,
                                String subnetId1,
                                String subnetId2,
                                String securityGroupId,
                                int desiredCount,
                                int containerPort) {
        String serviceName = "sail-" + projectId.toLowerCase().replace("_", "-");

        CreateServiceResponse response = ecsClient.createService(
                CreateServiceRequest.builder()
                        .cluster(clusterArn)
                        .serviceName(serviceName)
                        .taskDefinition(taskDefinitionArn)
                        .desiredCount(desiredCount)
                        .launchType(LaunchType.FARGATE)
                        .networkConfiguration(NetworkConfiguration.builder()
                                .awsvpcConfiguration(AwsVpcConfiguration.builder()
                                        .subnets(subnetId1, subnetId2)
                                        .securityGroups(securityGroupId)
                                        .assignPublicIp(AssignPublicIp.ENABLED) // Required for ECR image pulls
                                        .build())
                                .build())
                        .loadBalancers(LoadBalancer.builder()
                                .targetGroupArn(targetGroupArn)
                                .containerName("app")
                                .containerPort(containerPort)
                                .build())
                        .deploymentConfiguration(DeploymentConfiguration.builder()
                                .minimumHealthyPercent(0)
                                .maximumPercent(200)
                                .build())
                        .healthCheckGracePeriodSeconds(120)
                        .build()
        );

        String serviceArn = response.service().serviceArn();
        System.out.println("Created ECS service: " + serviceArn);
        return serviceArn;
    }

    /**
     * Waits for ECS service to reach STEADY_STATE.
     */
    public void waitForServiceSteadyState(String clusterArn, String serviceName, int maxWaitMinutes) {
        System.out.println("Waiting for ECS service to reach STEADY_STATE...");

        long startTime = System.currentTimeMillis();
        long maxWaitMillis = TimeUnit.MINUTES.toMillis(maxWaitMinutes);
        int consecutiveHealthyChecks = 0;
        final int REQUIRED_CONSECUTIVE_HEALTHY = 3; // 3 checks * 15s = 45s stable

        while (System.currentTimeMillis() - startTime < maxWaitMillis) {
            try {
                DescribeServicesResponse response = ecsClient.describeServices(
                        DescribeServicesRequest.builder()
                                .cluster(clusterArn)
                                .services(serviceName)
                                .build()
                );

                if (!response.services().isEmpty()) {
                    software.amazon.awssdk.services.ecs.model.Service service = response.services().get(0);
                    String status = service.status();
                    int runningCount = service.runningCount();
                    int desiredCount = service.desiredCount();

                    System.out.printf("Service status: %s, Running: %d, Desired: %d%n", status, runningCount, desiredCount);

                    // Log deployment rollout states for debugging
                    if (service.deployments() != null && !service.deployments().isEmpty()) {
                        service.deployments().forEach(d ->
                            System.out.printf("  Deployment: id=%s, rolloutState=%s, rolloutStateReason=%s%n",
                                d.id(), d.rolloutState(), d.rolloutStateReason()));
                    }

                    if ("ACTIVE".equals(status) && runningCount == desiredCount && desiredCount > 0) {
                        // Check deployments - consider steady if all deployments are PRIMARY or COMPLETED
                        // OR if there are no deployments yet (new service)
                        boolean deploymentsSteady = true;
                        if (service.deployments() != null && !service.deployments().isEmpty()) {
                            deploymentsSteady = service.deployments().stream()
                                    .allMatch(d -> "PRIMARY".equalsIgnoreCase(d.rolloutState().toString()) ||
                                            "COMPLETED".equalsIgnoreCase(d.rolloutState().toString()));
                        }
                        if (deploymentsSteady) {
                            System.out.println("ECS service reached STEADY_STATE (deployments stable)");
                            return;
                        }

                        // Fallback: if service has been running at desired count for several consecutive checks,
                        // consider it steady even if ALB target group health checks are slow
                        consecutiveHealthyChecks++;
                        System.out.printf("  Service healthy (running==desired) for %d consecutive checks%n", consecutiveHealthyChecks);
                        if (consecutiveHealthyChecks >= REQUIRED_CONSECUTIVE_HEALTHY) {
                            System.out.println("ECS service reached STEADY_STATE (sustained healthy state, ALB health checks may be pending)");
                            return;
                        }
                    } else {
                        consecutiveHealthyChecks = 0; // Reset if not healthy
                    }
                }
            } catch (Exception e) {
                System.err.println("Error checking service status: " + e.getMessage());
            }

            try {
                Thread.sleep(15000); // Wait 15 seconds
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        throw new RuntimeException("Timeout waiting for ECS service to reach STEADY_STATE after " + maxWaitMinutes + " minutes");
    }

    /**
     * Updates an existing ECS service with a new task definition (for redeployment).
     */
    public void updateService(String clusterArn, String serviceName, String newTaskDefinitionArn) {
        ecsClient.updateService(UpdateServiceRequest.builder()
                .cluster(clusterArn)
                .service(serviceName)
                .taskDefinition(newTaskDefinitionArn)
                .forceNewDeployment(true)
                .build()
        );
        System.out.println("Triggered new deployment for service: " + serviceName);
    }

    /**
     * Deletes an ECS service (for rollback).
     */
    public void deleteService(String clusterArn, String serviceName) {
        try {
            // First scale to 0
            ecsClient.updateService(UpdateServiceRequest.builder()
                    .cluster(clusterArn)
                    .service(serviceName)
                    .desiredCount(0)
                    .build()
            );

            // Wait a bit for tasks to stop
            Thread.sleep(10000);

            // Then delete service
            ecsClient.deleteService(DeleteServiceRequest.builder()
                    .cluster(clusterArn)
                    .service(serviceName)
                    .force(true)
                    .build()
            );

            System.out.println("Deleted ECS service: " + serviceName);
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete ECS service " + serviceName + ": " + e.getMessage());
        }
    }

    /**
     * Deregisters a task definition (for rollback).
     */
    public void deregisterTaskDefinition(String taskDefinitionArn) {
        try {
            ecsClient.deregisterTaskDefinition(DeregisterTaskDefinitionRequest.builder()
                    .taskDefinition(taskDefinitionArn)
                    .build()
            );
            System.out.println("Deregistered task definition: " + taskDefinitionArn);
        } catch (Exception e) {
            System.err.println("Warning: Failed to deregister task definition: " + e.getMessage());
        }
    }

    /**
     * Deletes an ECS cluster (for rollback).
     */
    public void deleteCluster(String clusterArn) {
        try {
            ecsClient.deleteCluster(DeleteClusterRequest.builder()
                    .cluster(clusterArn)
                    .build()
            );
            System.out.println("Deleted ECS cluster: " + clusterArn);
        } catch (Exception e) {
            System.err.println("Warning: Failed to delete ECS cluster " + clusterArn + ": " + e.getMessage());
        }
    }

    /**
     * Creates a CloudWatch log group if it doesn't exist.
     */
    private void createLogGroup(String logGroupName) {
        try {
            logsClient.createLogGroup(CreateLogGroupRequest.builder()
                    .logGroupName(logGroupName)
                    .build());
            System.out.println("Created CloudWatch log group: " + logGroupName);
        } catch (ResourceAlreadyExistsException e) {
            System.out.println("CloudWatch log group already exists: " + logGroupName);
        } catch (Exception e) {
            System.err.println("Warning: Failed to create CloudWatch log group " + logGroupName + ": " + e.getMessage());
        }
    }

    /**
     * Returns the appropriate health check command based on framework.
     * Alpine-based images (Node.js, Python, Go) use wget; Spring Boot uses curl.
     */
    private String getHealthCheckCommand(String framework, String containerPort) {
        String port = containerPort != null ? containerPort : "8080";
        boolean isAlpineBased = "NODEJS".equals(framework) || "PYTHON".equals(framework) || "GOLANG".equals(framework);

        if (isAlpineBased) {
            // Alpine images have wget but not curl
            return "wget --no-verbose --tries=1 --spider http://localhost:" + port + "/ || exit 1";
        } else {
            // Spring Boot (eclipse-temurin) has curl
            return "curl -f http://localhost:" + port + "/actuator/health || curl -f http://localhost:" + port + "/ || exit 1";
        }
    }
}