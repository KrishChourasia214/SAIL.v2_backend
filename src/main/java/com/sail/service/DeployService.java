package com.sail.service;

import com.sail.dto.DeployResult;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class DeployService {

    private final StaticDeployService staticDeployService;
    private final SpringDeployService springDeployService;
    private final ContainerizedDeployService containerizedDeployService;

    public DeployService(StaticDeployService staticDeployService,
                         SpringDeployService springDeployService,
                         ContainerizedDeployService containerizedDeployService) {
        this.staticDeployService = staticDeployService;
        this.springDeployService = springDeployService;
        this.containerizedDeployService = containerizedDeployService;
    }

    public DeployResult deploy(String projectId, String deploymentType, Map<String, String> envVars) {
        if ("STATIC".equals(deploymentType)) {
            return staticDeployService.deployStatic(projectId, envVars);
        } else if ("SPRINGBOOT".equals(deploymentType) ||
                   "SPRINGBOOT_MAVEN".equals(deploymentType) ||
                   "SPRINGBOOT_GRADLE".equals(deploymentType)) {
            return springDeployService.deploySpringBoot(projectId, envVars);
        } else if ("CONTAINERIZED".equals(deploymentType)) {
            return containerizedDeployService.deployContainerized(projectId, envVars);
        } else {
            DeployResult result = new DeployResult();
            result.setStatus("FAILED");
            result.setErrorMessage("Unknown deployment type: " + deploymentType);
            return result;
        }
    }
}

