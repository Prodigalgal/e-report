package com.pro.ereportbacken.model.dto;

import java.util.UUID;

import com.pro.ereportbacken.model.pojo.WorkOrderType;
import lombok.Data;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.pro.ereportbacken.security.DataScope;

import java.util.Set;
import java.util.Map;

@Data
public class WorkOrderFilterDTO {
    private String searchTerm;
    private String location;
    private Set<String> statuses;
    private String contactPerson;
    private String phone;
    private String reason;
    private Set<String> reportTypes;
    private String reportDateFrom;
    private String reportDateTo;

    private Set<WorkOrderType> accessibleReportTypes;
    private UUID accessMembershipId;
    private Set<WorkOrderType> tenantWideReporterTypes;
    private Map<WorkOrderType, Set<UUID>> reporterOrgUnitIdsByType;
    private Set<WorkOrderType> tenantWideParticipantTypes;
    private Map<WorkOrderType, Set<UUID>> participantOrgUnitIdsByType;
    private UUID tenantId;
    private Map<WorkOrderType, Set<UUID>> accessibleOrgUnitIdsByType;
    private Set<WorkOrderType> tenantWideClaimableTypes;
    private Map<WorkOrderType, Set<UUID>> claimableOrgUnitIdsByType;
    private Set<UUID> reportingOrgUnitIds;
    private Set<String> queues;
    private Set<UUID> selectedWorkOrderIds;

    // Server-computed only. Work order and dashboard scopes are independent intersections.
    @JsonIgnore
    private Map<WorkOrderType, Set<ScopeRule>> workOrderScopes;
    @JsonIgnore
    private Map<WorkOrderType, Set<UUID>> incomingTransferOrgIds;
    @JsonIgnore
    private Map<WorkOrderType, Set<ScopeRule>> claimScopes;
    @JsonIgnore
    private ScopeRule claimCollaboration;
    @JsonIgnore
    private Set<ScopeRule> dashboardScopes;

    public record ScopeRule(DataScope scope, Set<UUID> ids, UUID collaborationOrgId) {
        public ScopeRule {
            ids = Set.copyOf(ids);
        }
    }
}

