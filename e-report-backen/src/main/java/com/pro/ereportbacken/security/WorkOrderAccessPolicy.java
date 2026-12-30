package com.pro.ereportbacken.security;

import com.pro.ereportbacken.model.dto.WorkOrderFilterDTO;
import com.pro.ereportbacken.model.dto.WorkOrderFilterDTO.ScopeRule;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.EffectivePermissionGrant;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.Origin;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationRelationType;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransfer;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransferStatus;
import com.pro.ereportbacken.repository.WorkOrderOrganizationTransferRepository;
import com.pro.ereportbacken.time.UtcTime;
import com.pro.ereportbacken.model.pojo.User;
import com.pro.ereportbacken.model.pojo.WorkOrder;
import com.pro.ereportbacken.model.pojo.WorkOrderStatus;
import com.pro.ereportbacken.model.pojo.WorkOrderType;
import com.pro.ereportbacken.repository.UserRepository;
import com.pro.ereportbacken.repository.WorkOrderAssignmentRepository;
import com.pro.ereportbacken.repository.WorkOrderOrganizationParticipationRepository;
import com.pro.ereportbacken.service.UserAuthorizationCache;
import com.pro.ereportbacken.service.OrganizationHierarchyService;
import com.pro.ereportbacken.service.WorkOrderDepartmentParticipationService;
import jakarta.persistence.EntityNotFoundException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
public class WorkOrderAccessPolicy {

    private final UserRepository userRepository;
    private final TenantContext tenantContext;
    private final WorkOrderAssignmentRepository assignmentRepository;
    private final UserAuthorizationCache authorizationCache;
    private final OrganizationHierarchyService hierarchyService;
    private final WorkOrderOrganizationParticipationRepository organizationParticipationRepository;
    private final WorkOrderOrganizationTransferRepository transfers;
    private final WorkOrderDepartmentParticipationService departmentParticipationService;

    public WorkOrderAccessPolicy(UserRepository userRepository,
                                 TenantContext tenantContext,
                                 WorkOrderAssignmentRepository assignmentRepository,
                                 UserAuthorizationCache authorizationCache,
                                 OrganizationHierarchyService hierarchyService,
                                 WorkOrderOrganizationParticipationRepository organizationParticipationRepository,
                                 WorkOrderOrganizationTransferRepository transfers,
                                 WorkOrderDepartmentParticipationService departmentParticipationService) {
        this.userRepository = userRepository;
        this.tenantContext = tenantContext;
        this.assignmentRepository = assignmentRepository;
        this.authorizationCache = authorizationCache;
        this.hierarchyService = hierarchyService;
        this.organizationParticipationRepository = organizationParticipationRepository;
        this.transfers = transfers;
        this.departmentParticipationService = departmentParticipationService;
    }

    public User currentUserOrThrow() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || "anonymousUser".equals(authentication.getPrincipal())) {
            throw new AccessDeniedException("必须登录后才能访问工单。" );
        }
        UUID tenantId = tenantContext.requireTenantId();
        if (authentication.getPrincipal() instanceof TenantUserDetails tenantPrincipal) {
            return userRepository.findByTenantIdAndId(tenantId, tenantPrincipal.membershipId())
                    .orElseThrow(() -> new EntityNotFoundException("当前租户中不存在登录用户。"));
        }
        String username = resolveUsername(authentication.getPrincipal());
        return userRepository.findByTenantIdAndUsername(tenantId, username)
                .orElseThrow(() -> new EntityNotFoundException("当前租户中不存在登录用户。"));
    }

    public UUID currentTenantId() {
        return tenantContext.requireTenantId();
    }

    public String currentUsernameOrUnknown() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication == null ? "UNKNOWN_USER" : authentication.getName();
    }

    public UUID currentMembershipId() {
        return currentAuthorizationSnapshot().membershipId();
    }

    public Long currentAuthorizationVersion() {
        return currentAuthorizationSnapshot().authorizationVersion();
    }

    public Set<WorkOrderType> allowedTypesFor(WorkOrderAction... actions) {
        Set<String> authorities = currentAuthorizationSnapshot().authorities();
        Set<WorkOrderAction> requestedActions = Set.copyOf(Arrays.asList(actions));
        return PermissionCatalog.workOrderEntries().stream()
                .filter(entry -> requestedActions.stream()
                        .anyMatch(action -> authorities.contains(permissionFor(entry, action))
                                || hasReporterPermission(authorities, entry, action)))
                .map(PermissionCatalog.WorkOrderEntry::type)
                .collect(Collectors.toUnmodifiableSet());
    }

    public void requirePermission(WorkOrderType type, WorkOrderAction action) {
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        PermissionCatalog.WorkOrderEntry entry = PermissionCatalog.requireWorkOrderEntry(type);
        String permission = permissionFor(entry, action);
        if (!snapshot.authorities().contains(permission)
                && !hasReporterPermission(snapshot.authorities(), entry, action)) {
            throw new AccessDeniedException("当前账号没有执行该工单动作的权限：" + permission);
        }
    }

    public void requireActionAccess(WorkOrder workOrder, WorkOrderAction action) {
        requireSameTenant(workOrder);
        if (!hasScopedPermission(workOrder, action)) {
            throw new AccessDeniedException("当前账号没有执行该工单动作的权限：" + action);
        }
    }

    public boolean hasActionAccess(WorkOrder workOrder, WorkOrderAction action) {
        return Objects.equals(workOrder.getTenantId(), tenantContext.requireTenantId())
                && hasScopedPermission(workOrder, action);
    }

    public void requireOrganizationAccess(WorkOrder workOrder, WorkOrderAction action, UUID targetOrgId) {
        requireSameTenant(workOrder);
        String permission = permissionFor(PermissionCatalog.requireWorkOrderEntry(workOrder.type()), action);
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        if (!Objects.equals(workOrder.getOwnerOrgId(), targetOrgId)) {
            throw new AccessDeniedException("跨组织处理请由管理员发起调拨，待目标组织确认后再派单。");
        }
        if (!organizationAccessible(snapshot, targetOrgId)
                || snapshot.activeGrants(permission, UtcTime.now()).stream()
                    .noneMatch(g -> dispatchAllowed(snapshot, g, workOrder, targetOrgId))) {
            throw new AccessDeniedException("当前工单动作权限未覆盖目标组织。" );
        }
    }

    private boolean dispatchAllowed(UserAuthorizationSnapshot actor, EffectivePermissionGrant grant,
                                    WorkOrder order, UUID target) {
        UUID owner = order.getOwnerOrgId();
        UUID current = order.getResponsibleOrgId();
        UUID pending = order.getPendingAssignment() == null ? null : order.getPendingAssignment().getResponsibleOrgId();
        // Ordinary assignment must never substitute for a target organization's acceptance.
        if (!Objects.equals(owner, target)) return false;
        boolean priorCross = current != null && !current.equals(owner) || pending != null && !pending.equals(owner);
        if (!priorCross) return true;
        if (grant.scope() == DataScope.LEGACY) return actor.isBaselineAdministrator(UtcTime.now());
        return grant.origin() == Origin.COMPANY_ADMINISTRATOR && covers(grant.scopeIds(), owner)
                && (current == null || covers(grant.scopeIds(), current))
                && (pending == null || covers(grant.scopeIds(), pending));
    }

    private boolean administratorGrant(UserAuthorizationSnapshot actor, EffectivePermissionGrant grant) {
        return grant.origin() == Origin.COMPANY_ADMINISTRATOR
                || grant.scope() == DataScope.LEGACY && actor.isBaselineAdministrator(UtcTime.now());
    }

    public boolean canListTransferTargets() {
        UserAuthorizationSnapshot actor = currentAuthorizationSnapshot();
        return PermissionCatalog.workOrderEntries().stream().anyMatch(entry ->
                actor.activeGrants(entry.transferCreatePermission(), UtcTime.now()).stream()
                        .anyMatch(g -> administratorGrant(actor, g)));
    }

    private boolean canDecide(UserAuthorizationSnapshot actor, List<EffectivePermissionGrant> grants, UUID target) {
        return organizationAccessible(actor, target) && grants.stream().anyMatch(g -> administratorGrant(actor, g)
                && (g.scope() == DataScope.LEGACY || covers(g.scopeIds(), target)));
    }

    public boolean canDecideTransfer(WorkOrder order, WorkOrderAction action, WorkOrderOrganizationTransfer transfer) {
        if (action != WorkOrderAction.TRANSFER_ACCEPT && action != WorkOrderAction.TRANSFER_REJECT) return false;
        UserAuthorizationSnapshot actor = currentAuthorizationSnapshot();
        String code = permissionFor(PermissionCatalog.requireWorkOrderEntry(order.type()), action);
        return actor.tenantId().equals(order.getTenantId()) && currentTenantId().equals(order.getTenantId())
                && eligibleDecision(actor, order, action, transfer)
                && canDecide(actor, actor.activeGrants(code, UtcTime.now()), transfer.getTargetOrgUnitId());
    }

    private boolean eligibleDecision(UserAuthorizationSnapshot actor, WorkOrder order, WorkOrderAction action,
                                     WorkOrderOrganizationTransfer transfer) {
        return transfer.getStatus() == WorkOrderOrganizationTransferStatus.PENDING
                && order.getTenantId().equals(transfer.getTenantId()) && order.getId().equals(transfer.getWorkOrderId())
                && !order.lifecycleStatus().isTerminal()
                && transfer.getRequestedByMembershipId() != null
                && !actor.membershipId().equals(transfer.getRequestedByMembershipId())
                && (action == WorkOrderAction.TRANSFER_REJECT || order.lifecycleStatus() == WorkOrderStatus.PENDING_TRANSFER);
    }

    /** One dispatch grant must cover both the work order and the proposed target. */
    public boolean canAssignTo(WorkOrder order, WorkOrderAction action, User candidate, UUID departmentId) {
        if (action != WorkOrderAction.CREATE_ASSIGNMENT && action != WorkOrderAction.REASSIGN) return false;
        if (order.lifecycleStatus() == WorkOrderStatus.PENDING_TRANSFER) return false;
        UserAuthorizationSnapshot actor = currentAuthorizationSnapshot();
        if (!actor.tenantId().equals(order.getTenantId()) || !actor.tenantId().equals(candidate.getTenantId())
                || !Objects.equals(candidate.getOrgUnitId(), order.getOwnerOrgId())
                || !organizationAccessible(actor, order.getOwnerOrgId())
                || !organizationAccessible(actor, candidate.getOrgUnitId())) return false;
        String code = permissionFor(PermissionCatalog.requireWorkOrderEntry(order.type()), action);
        for (EffectivePermissionGrant source : actor.activeGrants(code, UtcTime.now())) {
            if (!dispatchAllowed(actor, source, order, candidate.getOrgUnitId())) continue;
            Set<UUID> ids = source.scopeIds();
            boolean allowed = switch (source.scope()) {
                case LEGACY -> true;
                case ORGANIZATION, ORGANIZATION_TREE, SPECIFIED_ORGANIZATIONS ->
                        covers(ids, order.getOwnerOrgId()) && covers(ids, candidate.getOrgUnitId());
                case REPORTING_DEPARTMENT -> covers(ids, order.getReportingDepartmentId())
                        && covers(ids, candidate.getDepartmentId()) && covers(ids, departmentId);
                case RESPONSIBLE_DEPARTMENT, DEPARTMENT, DEPARTMENT_TREE, SPECIFIED_DEPARTMENTS ->
                        covers(ids, order.getResponsibleDepartmentId())
                                && covers(ids, candidate.getDepartmentId()) && covers(ids, departmentId);
                default -> false;
            };
            if (allowed) return true;
        }
        return false;
    }

    public void requireAssignmentTarget(WorkOrder order, WorkOrderAction action, User candidate, UUID departmentId) {
        if (!canAssignTo(order, action, candidate, departmentId)) {
            throw new AccessDeniedException("派单权限未同时覆盖工单和目标处理人员。");
        }
    }

    /** Evaluate the post-assignment handler relationship before creating an assignment. */
    public boolean canRespondAfterAssignment(WorkOrder order, User candidate, UserAuthorizationSnapshot snapshot) {
        String permission = PermissionCatalog.requireWorkOrderEntry(order.type()).responseSubmitPermission();
        WorkOrderRelationships afterAssignment = new WorkOrderRelationships(
                isUserReporter(order, snapshot), false, true, false, true, null);
        return permits(snapshot, candidate, order, WorkOrderAction.SUBMIT_RESPONSE,
                afterAssignment, permission, false);
    }

    public void requireReadAccess(WorkOrder workOrder) {
        requireSameTenant(workOrder);
        if (!hasScopedPermission(workOrder, WorkOrderAction.VIEW)) {
            throw new AccessDeniedException("当前账号没有查看该工单的权限。" );
        }
    }

    public void requireAttachmentAccess(WorkOrder workOrder) {
        requireSameTenant(workOrder);
        if (!hasScopedPermission(workOrder, WorkOrderAction.READ_ATTACHMENT)) {
            throw new AccessDeniedException("当前账号没有读取该工单附件的权限。" );
        }
    }

    public void requireHistoryAccess(WorkOrder workOrder) {
        requireSameTenant(workOrder);
        if (!hasScopedPermission(workOrder, WorkOrderAction.HISTORY)) {
            throw new AccessDeniedException("当前账号没有查看该工单流转记录的权限。" );
        }
    }

    public boolean hasAuditAccess(WorkOrder workOrder) {
        return Objects.equals(workOrder.getTenantId(), tenantContext.requireTenantId())
                && hasScopedPermission(workOrder, WorkOrderAction.AUDIT);
    }

    public Set<String> allowedViews(WorkOrder workOrder) {
        requireSameTenant(workOrder);
        WorkOrderRelationships relationships = relationships(workOrder, currentAuthorizationSnapshot());
        Set<String> views = new LinkedHashSet<>();
        if (hasScopedPermission(workOrder, WorkOrderAction.VIEW, relationships)) views.add("DETAIL");
        if (hasScopedPermission(workOrder, WorkOrderAction.HISTORY, relationships)) views.add("HISTORY");
        if (hasScopedPermission(workOrder, WorkOrderAction.READ_ATTACHMENT, relationships)) views.add("ATTACHMENTS");
        if (hasScopedPermission(workOrder, WorkOrderAction.AUDIT, relationships)) views.add("AUDIT");
        return Set.copyOf(views);
    }

    public WorkOrderFilterDTO applySearchScope(WorkOrderFilterDTO filter) {
        return applyReadScope(filter, PermissionCatalog.WorkOrderEntry::viewPermission, false);
    }

    public WorkOrderFilterDTO applyExportScope(WorkOrderFilterDTO filter) {
        return applyReadScope(filter, PermissionCatalog.WorkOrderEntry::exportPermission, true);
    }

    private WorkOrderFilterDTO applyReadScope(
            WorkOrderFilterDTO filter,
            Function<PermissionCatalog.WorkOrderEntry, String> permissionSelector,
            boolean requireAtLeastOneGrant) {
        WorkOrderFilterDTO scopedFilter = filter == null ? new WorkOrderFilterDTO() : filter;
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        scopedFilter.setTenantId(snapshot.tenantId());
        scopedFilter.setAccessMembershipId(snapshot.membershipId());

        Set<WorkOrderType> tenantWideTypes = new LinkedHashSet<>();
        Set<WorkOrderType> tenantWideReporterTypes = new LinkedHashSet<>();
        Set<WorkOrderType> tenantWideParticipantTypes = new LinkedHashSet<>();
        Map<WorkOrderType, Set<UUID>> orgUnitsByType = new LinkedHashMap<>();
        Map<WorkOrderType, Set<UUID>> reporterOrgUnitsByType = new LinkedHashMap<>();
        Map<WorkOrderType, Set<UUID>> participantOrgUnitsByType = new LinkedHashMap<>();

        boolean hasGrant = false;
        LocalDateTime now = UtcTime.now();
        Set<UUID> naturalOrganizations = hierarchyService.descendantIds(snapshot.tenantId(), snapshot.orgUnitId());
        boolean systemRoot = snapshot.systemKey() == com.pro.ereportbacken.model.pojo.UserSystemKey.SUPER_ADMINISTRATOR;
        Map<WorkOrderType, Set<ScopeRule>> scoped = new LinkedHashMap<>();
        Map<WorkOrderType, Set<UUID>> incoming = new LinkedHashMap<>();
        ScopeRule collaboration = null;
        for (PermissionCatalog.WorkOrderEntry entry : PermissionCatalog.workOrderEntries()) {
            if (entry.viewPermission().equals(permissionSelector.apply(entry))) {
                for (String code : List.of(entry.transferAcceptPermission(), entry.transferRejectPermission())) {
                    for (var grant : snapshot.activeGrants(code, now)) {
                        if (administratorGrant(snapshot, grant)) {
                            incoming.computeIfAbsent(entry.type(), ignored -> new LinkedHashSet<>())
                                    .addAll(grant.scope() == DataScope.LEGACY ? naturalOrganizations : grant.scopeIds());
                        }
                    }
                }
            }
            for (EffectivePermissionGrant grant : snapshot.activeGrants(permissionSelector.apply(entry), now)) {
                hasGrant = true;
                if (grant.scope() != DataScope.LEGACY) {
                    if (grant.origin() == Origin.COMPANY_ADMINISTRATOR && entry.viewPermission().equals(grant.permissionName())) {
                        orgUnitsByType.computeIfAbsent(entry.type(), ignored -> new LinkedHashSet<>()).addAll(grant.scopeIds());
                    }
                    if (grant.scope() == DataScope.COLLABORATION && collaboration == null) {
                        collaboration = compileReadScope(grant);
                    }
                    ScopeRule rule = grant.scope() == DataScope.COLLABORATION ? collaboration : compileReadScope(grant);
                    scoped.computeIfAbsent(entry.type(), ignored -> new LinkedHashSet<>()).add(rule);
                    continue;
                }
                if (systemRoot) {
                    tenantWideTypes.add(entry.type());
                } else {
                    orgUnitsByType.computeIfAbsent(entry.type(), ignored -> new LinkedHashSet<>()).addAll(naturalOrganizations);
                }
                tenantWideReporterTypes.add(entry.type());
                tenantWideParticipantTypes.add(entry.type());
            }
        }
        scopedFilter.setIncomingTransferOrgIds(incoming);
        compileClaimQueue(scopedFilter, snapshot, now, collaboration);
        scopedFilter.setWorkOrderScopes(scoped);
        scopedFilter.setDashboardScopes(null);
        if (requireAtLeastOneGrant && !hasGrant) {
            throw new AccessDeniedException("当前账号没有导出工单的权限。");
        }
        scopedFilter.setAccessibleReportTypes(tenantWideTypes);
        scopedFilter.setAccessibleOrgUnitIdsByType(orgUnitsByType);
        scopedFilter.setTenantWideReporterTypes(tenantWideReporterTypes);
        scopedFilter.setReporterOrgUnitIdsByType(reporterOrgUnitsByType);
        scopedFilter.setTenantWideParticipantTypes(tenantWideParticipantTypes);
        scopedFilter.setParticipantOrgUnitIdsByType(participantOrgUnitsByType);
        scopedFilter.setTenantWideClaimableTypes(Set.of());
        scopedFilter.setClaimableOrgUnitIdsByType(Map.of());

        if (scopedFilter.getReportTypes() != null) {
            for (String reportType : scopedFilter.getReportTypes()) {
                if (!StringUtils.hasText(reportType) || "all".equalsIgnoreCase(reportType)) continue;
                try {
                    WorkOrderType.valueOf(reportType.trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException exception) {
                    throw new IllegalArgumentException("工单类型无效：" + reportType, exception);
                }
            }
        }
        return scopedFilter;
    }

    /** 待领取按当前用户可执行的动作筛选，同时仍受查看或导出范围限制。 */
    private void compileClaimQueue(WorkOrderFilterDTO filter, UserAuthorizationSnapshot actor, LocalDateTime now,
                                   ScopeRule collaboration) {
        Map<WorkOrderType, Set<ScopeRule>> claims = new LinkedHashMap<>();
        filter.setClaimScopes(claims);
        filter.setClaimCollaboration(null);
        if (filter.getQueues() == null || actor.orgUnitId() == null || filter.getQueues().stream()
                .noneMatch(q -> q != null && "CLAIMABLE".equalsIgnoreCase(q.trim()))) return;
        for (var entry : PermissionCatalog.workOrderEntries()) {
            for (var grant : actor.activeGrants(entry.claimPermission(), now)) {
                if (filter.getClaimCollaboration() == null) {
                    Set<UUID> peers = collaboration != null ? collaboration.ids()
                            : departmentParticipationService.collaboratingDepartments(currentUserOrThrow());
                    filter.setClaimCollaboration(new ScopeRule(DataScope.COLLABORATION, peers, actor.orgUnitId()));
                }
                ScopeRule rule = switch (grant.scope()) {
                    case LEGACY -> new ScopeRule(DataScope.ORGANIZATION, Set.of(actor.orgUnitId()), null);
                    case COLLABORATION -> filter.getClaimCollaboration().ids().isEmpty()
                            ? null : filter.getClaimCollaboration();
                    case DEPARTMENT, DEPARTMENT_TREE, SPECIFIED_DEPARTMENTS ->
                            new ScopeRule(DataScope.RESPONSIBLE_DEPARTMENT, grant.scopeIds(), null);
                    default -> compileReadScope(grant);
                };
                if (rule != null) claims.computeIfAbsent(entry.type(), ignored -> new LinkedHashSet<>()).add(rule);
            }
        }
    }

    public WorkOrderFilterDTO applyDashboardScope() {
        WorkOrderFilterDTO filter = applySearchScope(new WorkOrderFilterDTO());
        List<EffectivePermissionGrant> dashboardGrants = currentAuthorizationSnapshot()
                .activeGrants(PermissionCatalog.DASHBOARD_STATISTICS_VIEW, UtcTime.now());
        // The HTTP route checks the dashboard permission; legacy internal callers use the view scope.
        if (!dashboardGrants.isEmpty()
                && dashboardGrants.stream().noneMatch(grant -> grant.scope() == DataScope.LEGACY)) {
            filter.setDashboardScopes(dashboardGrants.stream()
                    .map(this::compileReadScope).collect(Collectors.toUnmodifiableSet()));
        }
        return filter;
    }

    private ScopeRule compileReadScope(EffectivePermissionGrant grant) {
        if (grant.scope() != DataScope.COLLABORATION) {
            return new ScopeRule(grant.scope(), grant.scopeIds(), null);
        }
        User operator = currentUserOrThrow();
        Set<UUID> departments = departmentParticipationService.collaboratingDepartments(operator);
        return new ScopeRule(DataScope.COLLABORATION, departments,
                departments.isEmpty() ? null : operator.getOrgUnitId());
    }

    public Set<String> allowedActions(WorkOrder workOrder) {
        requireSameTenant(workOrder);
        WorkOrderStatus status = workOrder.lifecycleStatus();
        if (status.isTerminal()) return Collections.emptySet();

        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        WorkOrderRelationships relationships = relationships(workOrder, snapshot);
        return allowedActions(workOrder, snapshot, relationships);
    }

    public Map<UUID, Set<String>> allowedActionsByWorkOrderId(Collection<WorkOrder> workOrders) {
        if (workOrders == null || workOrders.isEmpty()) {
            return Map.of();
        }
        List<WorkOrder> rows = List.copyOf(workOrders);
        UUID tenantId = tenantContext.requireTenantId();
        if (rows.stream().anyMatch(workOrder -> !tenantId.equals(workOrder.getTenantId()))) {
            throw new EntityNotFoundException("工单列表包含其他租户数据。" );
        }
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        User operator = currentUserOrThrow();
        Set<UUID> activeWorkOrderIds = rows.stream()
                .filter(workOrder -> !workOrder.lifecycleStatus().isTerminal())
                .map(WorkOrder::getId)
                .collect(Collectors.toSet());
        Set<UUID> historicalWorkOrderIds = activeWorkOrderIds.isEmpty()
                ? Set.of()
                : Set.copyOf(assignmentRepository.findAcceptedWorkOrderIds(
                tenantId, activeWorkOrderIds, snapshot.membershipId()));
        Set<UUID> withdrawalIds = rows.stream().filter(w -> withdrawCandidate(w, snapshot))
                .map(WorkOrder::getId).collect(Collectors.toSet());
        Set<UUID> handledIds = withdrawalIds.isEmpty() ? Set.of() : transfers.findPreviouslyHandledIds(tenantId, withdrawalIds);
        Map<UUID, Set<String>> actionsByWorkOrderId = new LinkedHashMap<>();
        for (WorkOrder workOrder : rows) {
            if (workOrder.lifecycleStatus().isTerminal()) {
                actionsByWorkOrderId.put(workOrder.getId(), Set.of());
                continue;
            }
            WorkOrderRelationships relationships = relationships(
                    workOrder, snapshot, historicalWorkOrderIds.contains(workOrder.getId()), handledIds);
            actionsByWorkOrderId.put(
                    workOrder.getId(),
                    allowedActions(workOrder, snapshot, relationships, operator));
        }
        return Map.copyOf(actionsByWorkOrderId);
    }

    private Set<String> allowedActions(WorkOrder workOrder,
                                       UserAuthorizationSnapshot snapshot,
                                       WorkOrderRelationships relationships) {
        return allowedActions(workOrder, snapshot, relationships, currentUserOrThrow());
    }

    private Set<String> allowedActions(WorkOrder workOrder,
                                       UserAuthorizationSnapshot snapshot,
                                       WorkOrderRelationships relationships,
                                       User operator) {
        WorkOrderStatus status = workOrder.lifecycleStatus();
        Set<String> actions = new LinkedHashSet<>();
        boolean hasCurrent = workOrder.getCurrentAssignment() != null
                && workOrder.getCurrentAssignment().isCurrent();
        boolean hasPending = workOrder.getPendingAssignment() != null
                && workOrder.getPendingAssignment().isPending();
        if ((status == WorkOrderStatus.SUBMITTED || status == WorkOrderStatus.IN_PROGRESS)
                && !hasCurrent && !hasPending && hasScopedPermission(workOrder, WorkOrderAction.CLAIM, relationships, operator)) {
            actions.add("CLAIM");
        }
        boolean unassignedRework = status == WorkOrderStatus.IN_PROGRESS
                && !hasCurrent
                && !hasPending
                && workOrder.getReworkCount() != null
                && workOrder.getReworkCount() > 0;
        if ((status == WorkOrderStatus.SUBMITTED || status == WorkOrderStatus.IN_PROGRESS)
                && !hasPending
                && !unassignedRework
                && hasScopedPermission(workOrder,
                hasCurrent ? WorkOrderAction.REASSIGN : WorkOrderAction.CREATE_ASSIGNMENT, relationships, operator)) {
            actions.add(hasCurrent ? "REASSIGN" : "ASSIGN");
        }
        if (status == WorkOrderStatus.SUBMITTED && hasPending
                && hasScopedPermission(workOrder, WorkOrderAction.REASSIGN, relationships, operator)) {
            actions.add("REASSIGN");
        }
        if (hasPending && Objects.equals(workOrder.getPendingAssignment().getAssignee().getId(), snapshot.membershipId())) {
            if (hasScopedPermission(workOrder, WorkOrderAction.ACCEPT_ASSIGNMENT, relationships, operator)) actions.add("ACCEPT_ASSIGNMENT");
            if (hasScopedPermission(workOrder, WorkOrderAction.REJECT_ASSIGNMENT, relationships, operator)) actions.add("REJECT_ASSIGNMENT");
        }
        if (status == WorkOrderStatus.IN_PROGRESS && isCurrentAssignee(workOrder)) {
            if (hasScopedPermission(workOrder, WorkOrderAction.SUBMIT_RESPONSE, relationships, operator)) actions.add("RESPOND");
            if (hasScopedPermission(workOrder, WorkOrderAction.HOLD, relationships, operator)) actions.add("HOLD");
        }
        if ((status == WorkOrderStatus.IN_PROGRESS
                || status == WorkOrderStatus.ON_HOLD
                || status == WorkOrderStatus.PENDING_VERIFICATION)
                && hasScopedPermission(workOrder, WorkOrderAction.REASSIGN, relationships, operator)) {
            actions.add("REASSIGN");
        }
        if (status == WorkOrderStatus.ON_HOLD && isCurrentAssignee(workOrder)
                && hasScopedPermission(workOrder, WorkOrderAction.RESUME, relationships, operator)) {
            actions.add("RESUME");
        }
        if (status == WorkOrderStatus.PENDING_VERIFICATION) {
            boolean ownResponse = workOrder.getCurrentResponse() != null
                    && workOrder.getCurrentResponse().getSubmittedBy() != null
                    && Objects.equals(workOrder.getCurrentResponse().getSubmittedBy().getId(), snapshot.membershipId());
            if (hasScopedPermission(workOrder, WorkOrderAction.APPROVE_VERIFICATION, relationships, operator)
                    && (!ownResponse || hasScopedPermission(
                    workOrder, WorkOrderAction.SELF_APPROVE_VERIFICATION, relationships, operator))) {
                actions.add("VERIFY_APPROVE");
            }
            if (hasScopedPermission(workOrder, WorkOrderAction.REJECT_VERIFICATION, relationships, operator)
                    && (!ownResponse || hasScopedPermission(
                    workOrder, WorkOrderAction.SELF_REJECT_VERIFICATION, relationships, operator))) {
                actions.add("VERIFY_REJECT");
            }
        }
        if (hasScopedPermission(workOrder, WorkOrderAction.CANCEL, relationships, operator)) actions.add("CANCEL");
        if (hasScopedPermission(workOrder, WorkOrderAction.TRANSFER_CREATE, relationships, operator)) {
            actions.add("TRANSFER_CREATE");
        }
        if (status == WorkOrderStatus.SUBMITTED && !hasCurrent
                && hasScopedPermission(workOrder, WorkOrderAction.WITHDRAW, relationships, operator)) {
            actions.add("WITHDRAW");
        }
        return Collections.unmodifiableSet(actions);
    }

    public boolean requiresSupervisoryVerificationOverride(WorkOrder workOrder,
                                                           WorkOrderAction verificationAction,
                                                           User submittedBy,
                                                           User verifier) {
        if (!isSelfVerification(submittedBy, verifier)) {
            return false;
        }
        WorkOrderAction selfAction = verificationAction == WorkOrderAction.APPROVE_VERIFICATION
                ? WorkOrderAction.SELF_APPROVE_VERIFICATION
                : WorkOrderAction.SELF_REJECT_VERIFICATION;
        return hasActionAccess(workOrder, selfAction);
    }

    public boolean isSelfVerification(User submittedBy, User verifier) {
        return submittedBy != null && Objects.equals(submittedBy.getId(), verifier.getId());
    }

    private boolean hasScopedPermission(WorkOrder workOrder, WorkOrderAction action) {
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        return hasScopedPermission(workOrder, action, relationships(workOrder, snapshot));
    }

    private boolean hasScopedPermission(WorkOrder workOrder,
                                        WorkOrderAction action,
                                        WorkOrderRelationships relationships) {
        User operator = action == WorkOrderAction.CLAIM ? currentUserOrThrow() : null;
        return hasScopedPermission(workOrder, action, relationships, operator);
    }

    private boolean hasScopedPermission(WorkOrder order, WorkOrderAction action,
                                        WorkOrderRelationships links, User operator) {
        UserAuthorizationSnapshot snapshot = currentAuthorizationSnapshot();
        PermissionCatalog.WorkOrderEntry entry = PermissionCatalog.requireWorkOrderEntry(order.type());
        String reporterPermission = reporterPermissionFor(entry, action);
        return permits(snapshot, operator, order, action, links, permissionFor(entry, action), false)
                || (reporterPermission != null && links.reporter()
                && permits(snapshot, operator, order, action, links, reporterPermission, true));
    }

    /** Evaluate the requested person's own grants, without replacing the inspecting administrator's context. */
    public boolean diagnose(UserAuthorizationSnapshot snapshot, User operator,
                            WorkOrder order, String permissionName) {
        if (!snapshot.tenantId().equals(order.getTenantId()) || !snapshot.tenantId().equals(operator.getTenantId())
                || !snapshot.membershipId().equals(operator.getId())) return false;
        PermissionCatalog.WorkOrderEntry entry = PermissionCatalog.requireWorkOrderEntry(order.type());
        for (WorkOrderAction action : WorkOrderAction.values()) {
            boolean reporterOnly = permissionName.equals(reporterPermissionFor(entry, action));
            if (reporterOnly || permissionName.equals(permissionFor(entry, action))) {
                return permits(snapshot, operator, order, action, relationships(order, snapshot), permissionName,
                        reporterOnly);
            }
        }
        return false;
    }

    private boolean permits(UserAuthorizationSnapshot snapshot, User operator, WorkOrder order,
                            WorkOrderAction action, WorkOrderRelationships links, String permission,
                            boolean reporterOnly) {
        if (reporterOnly && !links.reporter()) return false;
        List<EffectivePermissionGrant> sources = snapshot.activeGrants(permission, UtcTime.now());
        if (sources.isEmpty()) return false;
        boolean read = switch (action) {
            case VIEW, EXPORT, HISTORY, AUDIT, READ_ATTACHMENT -> true;
            default -> false;
        };
        if (action == WorkOrderAction.TRANSFER_ACCEPT || action == WorkOrderAction.TRANSFER_REJECT) {
            return transfers.findAllByTenantIdAndWorkOrderIdAndStatusOrderByRequestedAtAsc(
                            order.getTenantId(), order.getId(), WorkOrderOrganizationTransferStatus.PENDING)
                    .stream().anyMatch(row -> eligibleDecision(snapshot, order, action, row)
                            && canDecide(snapshot, sources, row.getTargetOrgUnitId()));
        }
        if (!read && order.lifecycleStatus() == WorkOrderStatus.PENDING_TRANSFER
                && action != WorkOrderAction.TRANSFER_CANCEL) return false;
        if (action == WorkOrderAction.TRANSFER_CREATE && !order.lifecycleStatus().canRequestTransfer()) return false;
        if (!read && !meetsActionRequirements(snapshot, operator, order, action, links)) return false;
        for (EffectivePermissionGrant source : sources) {
            if ((action == WorkOrderAction.TRANSFER_CREATE || action == WorkOrderAction.TRANSFER_CANCEL)
                    && !administratorGrant(snapshot, source)) continue;
            if ((action == WorkOrderAction.CREATE_ASSIGNMENT || action == WorkOrderAction.REASSIGN)
                    && !dispatchAllowed(snapshot, source, order, order.getOwnerOrgId())) continue;
            if (source.scope() == DataScope.LEGACY) {
                if (!read || links.reporter() || links.participant()
                        || readOrganizationAccessible(snapshot, order, action, hierarchyService.descendantIds(
                                snapshot.tenantId(), snapshot.orgUnitId()))) return true;
            } else if (withinScope(source, order, links, operator, read)
                    || source.origin() == Origin.COMPANY_ADMINISTRATOR
                    && (action == WorkOrderAction.VIEW || action == WorkOrderAction.HISTORY || action == WorkOrderAction.READ_ATTACHMENT)
                    && readOrganizationAccessible(snapshot, order, action, source.scopeIds())) {
                return true;
            }
        }
        return false;
    }

    private boolean meetsActionRequirements(UserAuthorizationSnapshot snapshot, User operator,
                                            WorkOrder order, WorkOrderAction action, WorkOrderRelationships links) {
        return switch (action) {
            case ACCEPT_ASSIGNMENT -> links.pendingHandler() && snapshot.orgUnitId() != null
                    && snapshot.orgUnitId().equals(order.getOwnerOrgId())
                    && snapshot.orgUnitId().equals(order.getPendingAssignment().getResponsibleOrgId());
            case REJECT_ASSIGNMENT -> links.pendingHandler();
            case SUBMIT_RESPONSE, HOLD, RESUME -> links.currentHandler();
            case WITHDRAW -> withdrawCandidate(order, snapshot) && !previouslyHandled(order, links);
            case SELF_APPROVE_VERIFICATION, SELF_REJECT_VERIFICATION ->
                    organizationAccessible(snapshot, order.getOwnerOrgId()) && links.responseSubmitter();
            case CLAIM -> Objects.equals(snapshot.orgUnitId(), order.getOwnerOrgId()) && operator != null
                    && departmentParticipationService.canCollaborateForClaim(
                    order.getTenantId(), order.getResponsibleDepartmentId(), operator);
            case CREATE_ASSIGNMENT, REASSIGN, APPROVE_VERIFICATION,
                    REJECT_VERIFICATION, CANCEL, TRANSFER_CREATE, TRANSFER_CANCEL ->
                    organizationAccessible(snapshot, order.getOwnerOrgId());
            case REPORT, TRANSFER_ACCEPT, TRANSFER_REJECT -> true;
            default -> false;
        };
    }

    private boolean withinScope(EffectivePermissionGrant grant, WorkOrder order,
                                WorkOrderRelationships links, User operator, boolean read) {
        Set<UUID> ids = grant.scopeIds();
        return switch (grant.scope()) {
            case SELF, REPORTER -> links.reporter();
            case PARTICIPANT -> links.participant();
            case ORGANIZATION, ORGANIZATION_TREE, SPECIFIED_ORGANIZATIONS -> covers(ids, order.getOwnerOrgId());
            case REPORTING_DEPARTMENT -> covers(ids, order.getReportingDepartmentId());
            case RESPONSIBLE_DEPARTMENT -> covers(ids, order.getResponsibleDepartmentId());
            case DEPARTMENT, DEPARTMENT_TREE, SPECIFIED_DEPARTMENTS -> read
                    ? departmentParticipationService.participates(order, ids)
                    : covers(ids, order.getResponsibleDepartmentId());
            case COLLABORATION -> {
                User acting = operator == null ? currentUserOrThrow() : operator;
                yield acting.getOrgUnitId().equals(order.getOwnerOrgId()) && acting.getDepartmentId() != null
                        && (order.getResponsibleDepartmentId() == null
                        ? !departmentParticipationService.collaboratingDepartments(acting).isEmpty()
                        : departmentParticipationService.canCollaborateForClaim(
                                order.getTenantId(), order.getResponsibleDepartmentId(), acting));
            }
            case LEGACY -> false;
        };
    }

    private static boolean covers(Set<UUID> ids, UUID id) {
        return id != null && ids.contains(id);
    }

    private boolean readOrganizationAccessible(UserAuthorizationSnapshot snapshot, WorkOrder order,
                                               WorkOrderAction action, Set<UUID> organizations) {
        if (organizations.contains(order.getOwnerOrgId())
                || snapshot.systemKey() == com.pro.ereportbacken.model.pojo.UserSystemKey.SUPER_ADMINISTRATOR) return true;
        var entry = PermissionCatalog.requireWorkOrderEntry(order.type());
        return organizationParticipationRepository.findByTenantIdAndWorkOrderIdOrderByStartedAtAsc(
                snapshot.tenantId(), order.getId()).stream()
                .filter(row -> Boolean.TRUE.equals(row.getActive()) && organizations.contains(row.getOrgUnitId()))
                .anyMatch(row -> row.getRelationType() != WorkOrderOrganizationRelationType.PENDING_TRANSFER_TARGET
                        || (action == WorkOrderAction.VIEW || action == WorkOrderAction.HISTORY || action == WorkOrderAction.READ_ATTACHMENT)
                        && (canDecide(snapshot, snapshot.activeGrants(entry.transferAcceptPermission(), UtcTime.now()), row.getOrgUnitId())
                        || canDecide(snapshot, snapshot.activeGrants(entry.transferRejectPermission(), UtcTime.now()), row.getOrgUnitId())));
    }

    private boolean organizationAccessible(UserAuthorizationSnapshot snapshot, UUID targetOrgId) {
        return snapshot.systemKey() == com.pro.ereportbacken.model.pojo.UserSystemKey.SUPER_ADMINISTRATOR
                || hierarchyService.treeContains(snapshot.tenantId(), snapshot.orgUnitId(), targetOrgId);
    }

    private void requireSameTenant(WorkOrder workOrder) {
        if (!Objects.equals(workOrder.getTenantId(), tenantContext.requireTenantId())) {
            throw new EntityNotFoundException("工单不存在：" + workOrder.getId());
        }
    }

    private boolean isCurrentAssignee(WorkOrder workOrder) {
        return isUserAssignee(workOrder, currentAuthorizationSnapshot());
    }

    private boolean isUserReporter(WorkOrder workOrder, UserAuthorizationSnapshot snapshot) {
        return workOrder.getReportedBy() != null
                && Objects.equals(workOrder.getReportedBy().getId(), snapshot.membershipId());
    }

    private boolean isUserAssignee(WorkOrder workOrder, UserAuthorizationSnapshot snapshot) {
        return workOrder.getCurrentAssignment() != null
                && workOrder.getCurrentAssignment().isCurrent()
                && Objects.equals(workOrder.getCurrentAssignment().getAssignee().getId(), snapshot.membershipId());
    }

    private boolean isCurrentResponsibleHandler(WorkOrder workOrder, UserAuthorizationSnapshot snapshot) {
        return workOrder.getCurrentAssignment() != null
                && workOrder.getCurrentAssignment().isCurrent()
                && Objects.equals(workOrder.getCurrentAssignment().getAssignee().getId(), snapshot.membershipId());
    }

    private boolean previouslyHandled(WorkOrder order, WorkOrderRelationships links) {
        // 列表按页查询一次，详情和写命令使用当前工单历史。
        if (links.handledIds() != null) return links.handledIds().contains(order.getId());
        return !transfers.findPreviouslyHandledIds(order.getTenantId(), Set.of(order.getId())).isEmpty();
    }

    private boolean withdrawCandidate(WorkOrder order, UserAuthorizationSnapshot actor) {
        return order.lifecycleStatus() == WorkOrderStatus.SUBMITTED && order.getAcceptedAt() == null
                && order.getCurrentAssignment() == null && isUserReporter(order, actor)
                && order.getOwnerOrgId() != null && order.getOwnerOrgId().equals(order.getReportingOrgId())
                && order.getOwnerOrgId().equals(actor.orgUnitId());
    }

    private WorkOrderRelationships relationships(WorkOrder workOrder, UserAuthorizationSnapshot snapshot) {
        boolean historicalHandler = assignmentRepository
                .existsByTenantIdAndWorkOrderIdAndAssigneeIdAndAcceptedAtIsNotNull(
                        workOrder.getTenantId(), workOrder.getId(), snapshot.membershipId());
        return relationships(workOrder, snapshot, historicalHandler, null);
    }

    private WorkOrderRelationships relationships(WorkOrder workOrder,
                                                 UserAuthorizationSnapshot snapshot,
                                                 boolean historicalHandler, Set<UUID> handledIds) {
        boolean pendingHandler = workOrder.getPendingAssignment() != null
                && workOrder.getPendingAssignment().isPending()
                && Objects.equals(workOrder.getPendingAssignment().getAssignee().getId(), snapshot.membershipId());
        boolean currentHandler = isCurrentResponsibleHandler(workOrder, snapshot);
        boolean responseSubmitter = workOrder.getCurrentResponse() != null
                && workOrder.getCurrentResponse().getSubmittedBy() != null
                && Objects.equals(workOrder.getCurrentResponse().getSubmittedBy().getId(), snapshot.membershipId());
        return new WorkOrderRelationships(
                isUserReporter(workOrder, snapshot),
                pendingHandler,
                currentHandler,
                responseSubmitter,
                pendingHandler || currentHandler || historicalHandler, handledIds
        );
    }

    private UserAuthorizationSnapshot currentAuthorizationSnapshot() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof TenantUserDetails principal
                && principal.authorizationSnapshot() != null) {
            return principal.authorizationSnapshot();
        }
        return authorizationCache.snapshot(currentUserOrThrow());
    }

    private String resolveUsername(Object principal) {
        String username = switch (principal) {
            case UserDetails userDetails -> userDetails.getUsername();
            case String value -> value;
            default -> "";
        };
        if (!StringUtils.hasText(username)) {
            throw new AccessDeniedException("无法识别当前登录用户。" );
        }
        return username;
    }

    private boolean hasReporterPermission(Set<String> authorities,
                                          PermissionCatalog.WorkOrderEntry entry,
                                          WorkOrderAction action) {
        String permission = reporterPermissionFor(entry, action);
        return permission != null && authorities.contains(permission);
    }

    private String reporterPermissionFor(PermissionCatalog.WorkOrderEntry entry, WorkOrderAction action) {
        return switch (action) {
            case APPROVE_VERIFICATION -> entry.reporterApprovePermission();
            case REJECT_VERIFICATION -> entry.reporterRejectPermission();
            default -> null;
        };
    }

    private String permissionFor(PermissionCatalog.WorkOrderEntry entry, WorkOrderAction action) {
        return switch (action) {
            case REPORT -> entry.reportPermission();
            case CLAIM -> entry.claimPermission();
            case ACCEPT_ASSIGNMENT -> entry.assignmentAcceptPermission();
            case REJECT_ASSIGNMENT -> entry.assignmentRejectPermission();
            case SUBMIT_RESPONSE -> entry.responseSubmitPermission();
            case CREATE_ASSIGNMENT -> entry.assignmentCreatePermission();
            case REASSIGN -> entry.assignmentReassignPermission();
            case APPROVE_VERIFICATION -> entry.verificationApprovePermission();
            case REJECT_VERIFICATION -> entry.verificationRejectPermission();
            case SELF_APPROVE_VERIFICATION -> entry.verificationSelfApprovePermission();
            case SELF_REJECT_VERIFICATION -> entry.verificationSelfRejectPermission();
            case CANCEL -> entry.cancelPermission();
            case WITHDRAW -> entry.withdrawPermission();
            case HOLD -> entry.holdPermission();
            case RESUME -> entry.resumePermission();
            case TRANSFER_CREATE -> entry.transferCreatePermission();
            case TRANSFER_ACCEPT -> entry.transferAcceptPermission();
            case TRANSFER_REJECT -> entry.transferRejectPermission();
            case TRANSFER_CANCEL -> entry.transferCancelPermission();
            case VIEW -> entry.viewPermission();
            case EXPORT -> entry.exportPermission();
            case HISTORY -> entry.historyPermission();
            case AUDIT -> entry.auditPermission();
            case READ_ATTACHMENT -> entry.attachmentReadPermission();
        };
    }

    private record WorkOrderRelationships(
            boolean reporter,
            boolean pendingHandler,
            boolean currentHandler,
            boolean responseSubmitter,
            boolean participant,
            Set<UUID> handledIds
    ) {
    }
}
