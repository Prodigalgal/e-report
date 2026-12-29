package com.pro.ereportbacken.repository;

import com.pro.ereportbacken.model.pojo.PositionAssignment;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PositionAssignmentRepository extends JpaRepository<PositionAssignment, UUID> {
    @EntityGraph(attributePaths = "rules")
    List<PositionAssignment> findByTenantIdAndMembershipIdAndRevokedAtIsNullOrderByValidFromDesc(
            UUID tenantId, UUID membershipId);
    Optional<PositionAssignment> findByTenantIdAndId(UUID tenantId, UUID id);
    List<PositionAssignment> findByTenantIdAndParentIdAndRevokedAtIsNull(UUID tenantId, UUID parentId);
    long countByTenantIdAndProfileIdAndRevokedAtIsNull(UUID tenantId, UUID profileId);
}
