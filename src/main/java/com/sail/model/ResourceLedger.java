package com.sail.model;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Persists every AWS resource created during a SAIL deployment
 * so failed deployments can roll back cleanly and successful ones can be torn down.
 */
@Entity
@Table(name = "resource_ledger")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ResourceLedger {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private String id;

    @Column(nullable = false)
    private String projectId;

    @Column(nullable = false)
    private int stepOrder;

    @Column(nullable = false)
    private String resourceType;

    @Column(nullable = false)
    private String resourceId;

    private String metadata;

    @Column(nullable = false)
    private String status; // CREATED, ROLLED_BACK, ROLLBACK_FAILED

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
