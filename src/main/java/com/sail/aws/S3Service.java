package com.sail.aws;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;

@Service
public class S3Service {

    private final S3Client s3Client;
    private final String region;
    private final String bucketPrefix;

    public S3Service(S3Client s3Client, 
                     @Value("${aws.region}") String region,
                     @Value("${aws.s3.bucket.prefix}") String bucketPrefix) {
        this.s3Client = s3Client;
        this.region = region;
        this.bucketPrefix = bucketPrefix;
    }

    public String createBucket(String bucketName) {
        try {
            boolean exists = bucketExists(bucketName);
            if (!exists) {
                CreateBucketRequest createRequest = CreateBucketRequest.builder()
                        .bucket(bucketName)
                        .build();
                s3Client.createBucket(createRequest);
            }

            disablePublicAccessBlock(bucketName);
            enableStaticWebsiteHosting(bucketName);
            setBucketPublicReadPolicy(bucketName);

            return bucketName;
        } catch (Exception e) {
            throw new RuntimeException("Failed to create/configure S3 bucket: " + e.getMessage(), e);
        }
    }

    /**
     * Creates a private S3 bucket (public access blocked) to serve as a CloudFront OAC origin.
     */
    public String createPrivateBucketForCloudFront(String bucketName) {
        try {
            if (!bucketExists(bucketName)) {
                s3Client.createBucket(CreateBucketRequest.builder()
                        .bucket(bucketName)
                        .build());
            }

            PublicAccessBlockConfiguration blockAll = PublicAccessBlockConfiguration.builder()
                    .blockPublicAcls(true)
                    .ignorePublicAcls(true)
                    .blockPublicPolicy(true)
                    .restrictPublicBuckets(true)
                    .build();

            s3Client.putPublicAccessBlock(PutPublicAccessBlockRequest.builder()
                    .bucket(bucketName)
                    .publicAccessBlockConfiguration(blockAll)
                    .build());

            return bucketName;
        } catch (Exception e) {
            throw new RuntimeException("Failed to create private S3 bucket: " + e.getMessage(), e);
        }
    }

    /**
     * Grants CloudFront Origin Access Control (OAC) read access to the private S3 bucket.
     */
    public void setCloudFrontOacBucketPolicy(String bucketName, String distributionArn) {
        String policy = """
            {
              "Version": "2012-10-17",
              "Statement": [
                {
                  "Sid": "AllowCloudFrontServicePrincipalReadOnly",
                  "Effect": "Allow",
                  "Principal": {
                    "Service": "cloudfront.amazonaws.com"
                  },
                  "Action": "s3:GetObject",
                  "Resource": "arn:aws:s3:::%s/*",
                  "Condition": {
                    "StringEquals": {
                      "AWS:SourceArn": "%s"
                    }
                  }
                }
              ]
            }
            """.formatted(bucketName, distributionArn);

        s3Client.putBucketPolicy(PutBucketPolicyRequest.builder()
                .bucket(bucketName)
                .policy(policy)
                .build());
    }

    /**
     * Empties all objects in an S3 bucket and deletes the bucket (used for rollback/teardown).
     */
    public void deleteBucketAndContents(String bucketName) {
        if (!bucketExists(bucketName)) {
            return;
        }

        ListObjectsV2Request listReq = ListObjectsV2Request.builder().bucket(bucketName).build();
        ListObjectsV2Response listResp;
        do {
            listResp = s3Client.listObjectsV2(listReq);
            for (S3Object obj : listResp.contents()) {
                s3Client.deleteObject(DeleteObjectRequest.builder()
                        .bucket(bucketName)
                        .key(obj.key())
                        .build());
            }
            listReq = listReq.toBuilder().continuationToken(listResp.nextContinuationToken()).build();
        } while (Boolean.TRUE.equals(listResp.isTruncated()));

        s3Client.deleteBucket(DeleteBucketRequest.builder().bucket(bucketName).build());
    }

    private boolean bucketExists(String bucketName) {
        try {
            s3Client.headBucket(HeadBucketRequest.builder().bucket(bucketName).build());
            return true;
        } catch (NoSuchBucketException e) {
            return false;
        }
    }

    public void uploadDirectory(String bucketName, String directoryPath) {
        uploadDirectory(bucketName, directoryPath, null);
    }

    public void uploadDirectory(String bucketName, String directoryPath, Path skipFile) {
        try {
            Path dirPath = Paths.get(directoryPath);
            Files.walk(dirPath)
                    .filter(Files::isRegularFile)
                    .filter(file -> skipFile == null || !file.equals(skipFile))
                    .forEach(file -> {
                        String key = dirPath.relativize(file).toString().replace("\\", "/");
                        uploadFile(bucketName, key, file.toFile());
                    });
        } catch (Exception e) {
            throw new RuntimeException("Failed to upload directory to S3: " + e.getMessage(), e);
        }
    }
 // inside S3Service
    public void uploadStaticSite(String bucketName, String siteRootPath) {
        try {
            Path root = Paths.get(siteRootPath);

            // 1. Find the main HTML file RECURSIVELY (entry point)
            Path entryHtml = findIndexHtmlRecursive(root).orElseThrow(
                    () -> new RuntimeException("No HTML file found in " + siteRootPath));

            // 2. Upload entry HTML as ROOT index.html (for S3 website hosting / CloudFront default root object)
            uploadFile(bucketName, "index.html", entryHtml.toFile());

            // 3. Upload ENTIRE directory structure preserving relative paths
            // Skip the entry HTML file since we already uploaded it as index.html
            uploadDirectory(bucketName, root.toString(), entryHtml);

        } catch (Exception e) {
            throw new RuntimeException("Failed to upload static site to S3: " + e.getMessage(), e);
        }
    }

    /**
     * Recursively finds index.html or the first .html file in the directory tree.
     */
    private java.util.Optional<Path> findIndexHtmlRecursive(Path root) {
        try (var stream = Files.walk(root)) {
            return stream
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase();
                        return name.equals("index.html") || name.endsWith(".html");
                    })
                    .findFirst();
        } catch (Exception e) {
            return java.util.Optional.empty();
        }
    }

    public void uploadFile(String bucketName, String key, File file) {
        try {
            PutObjectRequest putRequest = PutObjectRequest.builder()
                    .bucket(bucketName)
                    .key(key)
                    .contentType(getContentType(key))
                    .build();

            s3Client.putObject(putRequest, RequestBody.fromFile(file));
        } catch (Exception e) {
            throw new RuntimeException("Failed to upload file to S3: " + e.getMessage(), e);
        }
    }

    public String getWebsiteUrl(String bucketName) {
        return String.format("http://%s.s3-website.%s.amazonaws.com", bucketName, region);
    }

    public String generateBucketName() {
        return bucketPrefix + UUID.randomUUID().toString().substring(0, 8);
    }

    private void enableStaticWebsiteHosting(String bucketName) {
        try {
            WebsiteConfiguration websiteConfig = WebsiteConfiguration.builder()
                    .indexDocument(IndexDocument.builder().suffix("index.html").build())
                    .errorDocument(ErrorDocument.builder().key("error.html").build())
                    .build();

            PutBucketWebsiteRequest websiteRequest = PutBucketWebsiteRequest.builder()
                    .bucket(bucketName)
                    .websiteConfiguration(websiteConfig)
                    .build();

            s3Client.putBucketWebsite(websiteRequest);
        } catch (Exception e) {
            // Log error but don't fail
            System.err.println("Warning: Could not enable static website hosting: " + e.getMessage());
        }
    }
    
    private void disablePublicAccessBlock(String bucketName) {
        try {
            PublicAccessBlockConfiguration config = PublicAccessBlockConfiguration.builder()
                    .blockPublicAcls(false)
                    .ignorePublicAcls(false)
                    .blockPublicPolicy(false)
                    .restrictPublicBuckets(false)
                    .build();

            PutPublicAccessBlockRequest request = PutPublicAccessBlockRequest.builder()
                    .bucket(bucketName)
                    .publicAccessBlockConfiguration(config)
                    .build();

            s3Client.putPublicAccessBlock(request);
            System.out.println("Disabled Block Public Access for bucket: " + bucketName);
        } catch (Exception e) {
            throw new RuntimeException("Failed to disable public access block: " + e.getMessage(), e);
        }
    }

    private void setBucketPublicReadPolicy(String bucketName) {
        String policy = """
            {
              "Version": "2012-10-17",
              "Statement": [
                {
                  "Sid": "PublicReadForStaticWebsite",
                  "Effect": "Allow",
                  "Principal": "*",
                  "Action": "s3:GetObject",
                  "Resource": "arn:aws:s3:::%s/*"
                }
              ]
            }
            """.formatted(bucketName);

        PutBucketPolicyRequest policyRequest = PutBucketPolicyRequest.builder()
                .bucket(bucketName)
                .policy(policy)
                .build();

        try {
            s3Client.putBucketPolicy(policyRequest);
            System.out.println("Bucket policy applied for bucket: " + bucketName);
        } catch (S3Exception e) {
            // S3 returned an error (AccessDenied, MalformedPolicy, etc.)
            System.err.println("Failed to set bucket policy for " + bucketName +
                    ": " + e.awsErrorDetails().errorCode() + " - " +
                    e.awsErrorDetails().errorMessage());
            throw new RuntimeException("Could not set public read policy for bucket " + bucketName, e);
        } catch (Exception e) {
            // Any other unexpected error
            System.err.println("Unexpected error while setting bucket policy for " + bucketName +
                    ": " + e.getMessage());
            throw new RuntimeException("Could not set public read policy for bucket " + bucketName, e);
        }
    }
    
    private String getContentType(String fileName) {
        String extension = fileName.substring(fileName.lastIndexOf('.') + 1).toLowerCase();
        switch (extension) {
            case "html": return "text/html";
            case "css": return "text/css";
            case "js": return "application/javascript";
            case "json": return "application/json";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "svg": return "image/svg+xml";
            default: return "application/octet-stream";
        }
    }
}

