package com.sail.aws;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.*;

import java.util.UUID;

/**
 * Manages Amazon CloudFront distributions and Origin Access Control (OAC)
 * for static website deployments, keeping S3 origins private with HTTPS delivery.
 */
@Service
public class CloudFrontService {

    private final CloudFrontClient cloudFrontClient;
    private final String region;

    public CloudFrontService(CloudFrontClient cloudFrontClient,
                             @Value("${aws.region}") String region) {
        this.cloudFrontClient = cloudFrontClient;
        this.region = region;
    }

    public record CloudFrontDeployment(
            String distributionId,
            String distributionArn,
            String domainName,
            String oacId,
            String url
    ) {}

    /**
     * Creates an Origin Access Control (OAC) for an S3 bucket origin.
     */
    public String createOriginAccessControl(String bucketName) {
        String oacName = "sail-oac-" + bucketName + "-" + UUID.randomUUID().toString().substring(0, 6);

        OriginAccessControlConfig config = OriginAccessControlConfig.builder()
                .name(oacName)
                .description("SAIL OAC for private S3 static origin " + bucketName)
                .originAccessControlOriginType("s3")
                .signingBehavior("always")
                .signingProtocol("sigv4")
                .build();

        CreateOriginAccessControlResponse response = cloudFrontClient.createOriginAccessControl(
                CreateOriginAccessControlRequest.builder()
                        .originAccessControlConfig(config)
                        .build()
        );

        return response.originAccessControl().id();
    }

    /**
     * Creates a CloudFront distribution backed by the given S3 bucket using OAC.
     */
    public CloudFrontDeployment createDistribution(String bucketName, String oacId) {
        String originDomain = String.format("%s.s3.%s.amazonaws.com", bucketName, region);
        String originId = "S3-" + bucketName;
        String callerReference = "sail-" + bucketName + "-" + System.currentTimeMillis();

        Origin s3Origin = Origin.builder()
                .id(originId)
                .domainName(originDomain)
                .originAccessControlId(oacId)
                .s3OriginConfig(S3OriginConfig.builder().originAccessIdentity("").build())
                .build();

        // AWS Managed CachingOptimized policy ID: 658327ea-f89d-4fab-a63d-7e88639e58f6
        DefaultCacheBehavior defaultCacheBehavior = DefaultCacheBehavior.builder()
                .targetOriginId(originId)
                .viewerProtocolPolicy(ViewerProtocolPolicy.REDIRECT_TO_HTTPS)
                .allowedMethods(AllowedMethods.builder()
                        .quantity(2)
                        .items(Method.GET, Method.HEAD)
                        .cachedMethods(CachedMethods.builder()
                                .quantity(2)
                                .items(Method.GET, Method.HEAD)
                                .build())
                        .build())
                .cachePolicyId("658327ea-f89d-4fab-a63d-7e88639e58f6")
                .compress(true)
                .build();

        // SPA-friendly error responses: 403/404 -> /index.html
        CustomErrorResponses customErrorResponses = CustomErrorResponses.builder()
                .quantity(2)
                .items(
                        CustomErrorResponse.builder()
                                .errorCode(403)
                                .responsePagePath("/index.html")
                                .responseCode("200")
                                .build(),
                        CustomErrorResponse.builder()
                                .errorCode(404)
                                .responsePagePath("/index.html")
                                .responseCode("200")
                                .build()
                )
                .build();

        DistributionConfig distributionConfig = DistributionConfig.builder()
                .callerReference(callerReference)
                .comment("SAIL static deployment for " + bucketName)
                .enabled(true)
                .defaultRootObject("index.html")
                .priceClass(PriceClass.PRICE_CLASS_100)
                .origins(Origins.builder().quantity(1).items(s3Origin).build())
                .defaultCacheBehavior(defaultCacheBehavior)
                .customErrorResponses(customErrorResponses)
                .build();

        CreateDistributionResponse response = cloudFrontClient.createDistribution(
                CreateDistributionRequest.builder()
                        .distributionConfig(distributionConfig)
                        .build()
        );

        Distribution dist = response.distribution();
        return new CloudFrontDeployment(
                dist.id(),
                dist.arn(),
                dist.domainName(),
                oacId,
                "https://" + dist.domainName()
        );
    }

    /**
     * Invalidates all cached paths for a CloudFront distribution.
     */
    public void invalidateCache(String distributionId) {
        InvalidationBatch batch = InvalidationBatch.builder()
                .callerReference("sail-inv-" + System.currentTimeMillis())
                .paths(Paths.builder().quantity(1).items("/*").build())
                .build();

        cloudFrontClient.createInvalidation(CreateInvalidationRequest.builder()
                .distributionId(distributionId)
                .invalidationBatch(batch)
                .build());
    }

    /**
     * Disables and deletes a CloudFront distribution (used during rollback/teardown).
     * Note: CloudFront requires a distribution to be disabled before deletion.
     */
    public void deleteDistribution(String distributionId) {
        GetDistributionResponse getResp = cloudFrontClient.getDistribution(
                GetDistributionRequest.builder().id(distributionId).build()
        );
        Distribution dist = getResp.distribution();
        String etag = getResp.eTag();

        if (Boolean.TRUE.equals(dist.distributionConfig().enabled())) {
            DistributionConfig disabledConfig = dist.distributionConfig().toBuilder()
                    .enabled(false)
                    .build();

            UpdateDistributionResponse updateResp = cloudFrontClient.updateDistribution(
                    UpdateDistributionRequest.builder()
                            .id(distributionId)
                            .ifMatch(etag)
                            .distributionConfig(disabledConfig)
                            .build()
            );
            etag = updateResp.eTag();
        }

        // Wait briefly for distribution to reach Deployed state if possible, then delete
        for (int attempt = 0; attempt < 20; attempt++) {
            GetDistributionResponse statusResp = cloudFrontClient.getDistribution(
                    GetDistributionRequest.builder().id(distributionId).build()
            );
            if ("Deployed".equalsIgnoreCase(statusResp.distribution().status())) {
                etag = statusResp.eTag();
                break;
            }
            try {
                Thread.sleep(15_000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        cloudFrontClient.deleteDistribution(DeleteDistributionRequest.builder()
                .id(distributionId)
                .ifMatch(etag)
                .build());
    }

    /**
     * Deletes an Origin Access Control (used during rollback/teardown).
     */
    public void deleteOriginAccessControl(String oacId) {
        GetOriginAccessControlResponse resp = cloudFrontClient.getOriginAccessControl(
                GetOriginAccessControlRequest.builder().id(oacId).build()
        );
        cloudFrontClient.deleteOriginAccessControl(DeleteOriginAccessControlRequest.builder()
                .id(oacId)
                .ifMatch(resp.eTag())
                .build());
    }
}
