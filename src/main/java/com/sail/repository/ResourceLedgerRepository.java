package com.sail.repository;

import com.sail.model.ResourceLedger;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ResourceLedgerRepository extends JpaRepository<ResourceLedger, String> {
    List<ResourceLedger> findByProjectIdOrderByStepOrderDesc(String projectId);
}
