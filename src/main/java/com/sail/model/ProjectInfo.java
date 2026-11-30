package com.sail.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

@Entity
@Table(name = "project_info")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ProjectInfo {
    @Id
    @Column(nullable = false)
    private String projectId;

    @Column(nullable = false)
    private String fileName;

    private Double sizeMB;
    private String projectType; // STATIC, SPRINGBOOT, SPRINGBOOT_MAVEN, SPRINGBOOT_GRADLE, NODEJS, PYTHON, GOLANG
    private String extractedPath;
    private String status; // RECEIVED, SCANNED, DEPLOYED, FAILED

    @ElementCollection
    @CollectionTable(name = "project_metadata", joinColumns = @JoinColumn(name = "project_id"))
    @MapKeyColumn(name = "meta_key")
    @Column(name = "meta_value", columnDefinition = "TEXT")
    private Map<String, String> metadata;
}

