package com.sail.service;

import com.sail.aws.CloudFrontService;
import com.sail.aws.CloudFrontService.CloudFrontDeployment;
import com.sail.aws.S3Service;
import com.sail.dto.DeployResult;
import com.sail.model.ProjectInfo;
import com.sail.repository.ProjectInfoRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class StaticDeployService {

    private final S3Service s3Service;
    private final CloudFrontService cloudFrontService;
    private final RollbackService rollbackService;
    private final ProjectInfoRepository projectInfoRepository;
    private final String region;

    public StaticDeployService(S3Service s3Service,
                               CloudFrontService cloudFrontService,
                               RollbackService rollbackService,
                               ProjectInfoRepository projectInfoRepository,
                               @Value("${aws.region}") String region) {
        this.s3Service = s3Service;
        this.cloudFrontService = cloudFrontService;
        this.rollbackService = rollbackService;
        this.projectInfoRepository = projectInfoRepository;
        this.region = region;
    }

    public DeployResult deployStatic(String projectId, Map<String, String> envVars) {
        // envVars not used for static deploy (S3 + CloudFront only), kept for interface consistency
        RollbackService.DeploymentTracker tracker = rollbackService.startTracking(projectId);
        ProjectInfo projectInfo = null;

        try {
            projectInfo = projectInfoRepository.findById(projectId)
                    .orElseThrow(() -> new RuntimeException("Project not found: " + projectId));

            if (!"STATIC".equals(projectInfo.getProjectType())) {
                throw new RuntimeException("Project is not a static website");
            }

            // 1. Create private S3 bucket (public access blocked; CloudFront OAC will serve it)
            String bucketName = s3Service.generateBucketName();
            s3Service.createPrivateBucketForCloudFront(bucketName);
            tracker.track(RollbackService.TYPE_S3_BUCKET, bucketName);

            // 2. Upload static site files
            s3Service.uploadStaticSite(bucketName, projectInfo.getExtractedPath());

            // 3. Create CloudFront Origin Access Control (OAC)
            String oacId = cloudFrontService.createOriginAccessControl(bucketName);
            tracker.track(RollbackService.TYPE_CLOUDFRONT_OAC, oacId);

            // 4. Create CloudFront distribution (HTTPS + SPA error routing)
            CloudFrontDeployment cf = cloudFrontService.createDistribution(bucketName, oacId);
            tracker.track(RollbackService.TYPE_CLOUDFRONT_DISTRIBUTION, cf.distributionId(), oacId);

            // 5. Grant CloudFront OAC read access on the private S3 bucket
            s3Service.setCloudFrontOacBucketPolicy(bucketName, cf.distributionArn());

            // 6. Persist project status & resource ledger
            projectInfo.setStatus("DEPLOYED");
            projectInfoRepository.save(projectInfo);
            tracker.persistOnSuccess();

            DeployResult result = new DeployResult();
            result.setDeploymentType("STATIC");
            result.setUrl(cf.url());
            result.setBucket(bucketName);
            result.setCloudfrontDistributionId(cf.distributionId());
            result.setRegion(region);
            result.setStatus("SUCCESS");
            return result;

        } catch (Exception e) {
            String rollbackSummary = tracker.rollbackAll();
            if (projectInfo != null) {
                projectInfo.setStatus("FAILED");
                projectInfoRepository.save(projectInfo);
            }

            DeployResult result = new DeployResult();
            result.setDeploymentType("STATIC");
            result.setStatus("FAILED");
            result.setErrorMessage(e.getMessage());
            result.setRollbackSummary(rollbackSummary);
            return result;
        }
    }
}