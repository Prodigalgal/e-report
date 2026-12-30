package com.pro.ereportbacken.repository;

import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransfer;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransferStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface WorkOrderOrganizationTransferRepository
        extends JpaRepository<WorkOrderOrganizationTransfer, UUID> {

    List<WorkOrderOrganizationTransfer> findAllByTenantIdAndWorkOrderIdAndStatusOrderByRequestedAtAsc(
            UUID tenantId, UUID workOrderId, WorkOrderOrganizationTransferStatus status);

    List<WorkOrderOrganizationTransfer> findByTenantIdAndWorkOrderIdOrderByRequestedAtDesc(
            UUID tenantId, UUID workOrderId);

    /** 列表批量排除已处理或成功调拨过的工单，包括调回原组织的工单。 */
    @Query("""
            SELECT w.id FROM WorkOrder w WHERE w.tenantId = :tenant AND w.id IN :ids
              AND (EXISTS (SELECT t.id FROM WorkOrderOrganizationTransfer t
                           WHERE t.tenantId = w.tenantId AND t.workOrderId = w.id
                             AND t.status = com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransferStatus.ACCEPTED)
                OR EXISTS (SELECT a.id FROM WorkOrderAssignment a
                           WHERE a.tenantId = w.tenantId AND a.workOrder.id = w.id AND a.acceptedAt IS NOT NULL))
            """)
    java.util.Set<UUID> findPreviouslyHandledIds(@Param("tenant") UUID tenant, @Param("ids") java.util.Set<UUID> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT transfer FROM WorkOrderOrganizationTransfer transfer
            WHERE transfer.tenantId = :tenantId
              AND transfer.workOrderId = :workOrderId
              AND transfer.id = :transferId
            """)
    Optional<WorkOrderOrganizationTransfer> findForUpdate(
            @Param("tenantId") UUID tenantId,
            @Param("workOrderId") UUID workOrderId,
            @Param("transferId") UUID transferId);
}
