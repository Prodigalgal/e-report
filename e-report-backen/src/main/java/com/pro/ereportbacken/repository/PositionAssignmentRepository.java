package com.pro.ereportbacken.repository;

import com.pro.ereportbacken.model.pojo.PositionAssignment;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PositionAssignmentRepository extends JpaRepository<PositionAssignment, UUID> {
    // 列表只读取在任记录的名称，不加载规则或将它用作实际授权判定。
    @org.springframework.data.jpa.repository.Query("""
            select a.membershipId as memberId, a.displayName as title from PositionAssignment a
            where a.tenantId = :tenant and a.membershipId in :members and a.revokedAt is null
              and a.validFrom <= :at and (a.expiresAt is null or a.expiresAt > :at)
              and a.kind <> DELEGATION
            order by a.kind, a.validFrom, a.displayName
            """)
    List<RosterEntry> roster(UUID tenant, List<UUID> members, java.time.LocalDateTime at);

    interface RosterEntry {
        UUID getMemberId();
        String getTitle();
    }

    @EntityGraph(attributePaths = "rules")
    List<PositionAssignment> findByTenantIdAndMembershipIdAndRevokedAtIsNullOrderByValidFromDesc(
            UUID tenantId, UUID membershipId);
    Optional<PositionAssignment> findByTenantIdAndId(UUID tenantId, UUID id);
    List<PositionAssignment> findByTenantIdAndParentIdAndRevokedAtIsNull(UUID tenantId, UUID parentId);
    long countByTenantIdAndProfileIdAndRevokedAtIsNull(UUID tenantId, UUID profileId);
}
