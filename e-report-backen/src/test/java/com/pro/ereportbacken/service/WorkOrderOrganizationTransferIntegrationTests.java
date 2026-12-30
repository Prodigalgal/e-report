package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.dto.WorkOrderTransferCreateRequestDTO;
import com.pro.ereportbacken.model.dto.WorkOrderTransferDecisionRequestDTO;
import com.pro.ereportbacken.model.pojo.AssignmentSlot;
import com.pro.ereportbacken.model.pojo.AssignmentState;
import com.pro.ereportbacken.model.pojo.AssignmentType;
import com.pro.ereportbacken.model.pojo.User;
import com.pro.ereportbacken.model.pojo.UserStatus;
import com.pro.ereportbacken.model.pojo.WorkOrder;
import com.pro.ereportbacken.model.pojo.WorkOrderAssignment;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationRelationType;
import com.pro.ereportbacken.model.pojo.WorkOrderOrganizationTransferStatus;
import com.pro.ereportbacken.model.pojo.WorkOrderPriority;
import com.pro.ereportbacken.model.pojo.WorkOrderStatus;
import com.pro.ereportbacken.model.pojo.WorkOrderType;
import com.pro.ereportbacken.repository.UserRepository;
import com.pro.ereportbacken.repository.WorkOrderAssignmentRepository;
import com.pro.ereportbacken.repository.WorkOrderOrganizationParticipationRepository;
import com.pro.ereportbacken.repository.WorkOrderOrganizationTransferRepository;
import com.pro.ereportbacken.repository.WorkOrderRepository;
import com.pro.ereportbacken.security.PermissionCatalog;
import com.pro.ereportbacken.security.WorkOrderAction;
import com.pro.ereportbacken.security.DataScope;
import com.pro.ereportbacken.model.dto.WorkOrderFilterDTO;
import com.pro.ereportbacken.specification.WorkOrderSpecification;
import java.util.Set;
import com.pro.ereportbacken.security.TenantUserDetails;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot;
import com.pro.ereportbacken.security.WorkOrderAccessPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class WorkOrderOrganizationTransferIntegrationTests {

    @Autowired
    private WorkOrderOrganizationTransferService transferService;

    @Autowired
    private WorkOrderLifecycleService lifecycle;

    @Autowired
    private WorkOrderOrganizationParticipationService participationService;

    @Autowired
    private WorkOrderAccessPolicy accessPolicy;

    @Autowired
    private WorkOrderRepository workOrderRepository;

    @Autowired
    private WorkOrderAssignmentRepository assignmentRepository;

    @Autowired
    private WorkOrderOrganizationTransferRepository transferRepository;

    @Autowired
    private WorkOrderOrganizationParticipationRepository participationRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private DefaultTenantService defaultTenantService;

    @Autowired
    private WorkOrderService orders;

    @Autowired
    private SystemGrantProvisioningService grants;

    @Autowired
    private OrganizationHierarchyService hierarchy;

    @Autowired
    private UserAuthorizationCache snapshots;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void acceptedTransferChangesUniqueOwnerRevokesHandlersAndRetainsSourceVisibility() {
        UUID tenantId = defaultTenantService.requireDefaultTenant().getId();
        User sourceOperator = userRepository.findByTenantIdAndUsername(tenantId, "nanjing").orElseThrow();
        User targetOperator = userRepository.findByTenantIdAndUsername(tenantId, "zhangpu").orElseThrow();
        User unrelatedOperator = userRepository.findByTenantIdAndUsername(tenantId, "xiangcheng").orElseThrow();
        WorkOrder workOrder = workOrder(sourceOperator);
        participationService.recordSubmitted(workOrder, sourceOperator.getId());
        WorkOrderAssignment assignment = assignment(workOrder, sourceOperator);
        workOrder.setCurrentAssignment(assignment);
        workOrder.transitionTo(WorkOrderStatus.IN_PROGRESS);
        workOrder = workOrderRepository.saveAndFlush(workOrder);

        authenticateAdmin(sourceOperator,
                permission(WorkOrderType.NETWORK_FAULT).viewPermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferCreatePermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferCancelPermission());
        var requested = transferService.request(workOrder.getId(), new WorkOrderTransferCreateRequestDTO(
                targetOperator.getOrgUnitId(), workOrder.getVersion(), "南靖完整移交漳浦处理"));
        assertThat(requested.status()).isEqualTo(WorkOrderOrganizationTransferStatus.PENDING.name());

        authenticateAdmin(targetOperator,
                permission(WorkOrderType.NETWORK_FAULT).viewPermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferAcceptPermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferRejectPermission());
        accessPolicy.requireReadAccess(workOrder);
        assertThat(participationRepository.findByTenantIdAndWorkOrderIdOrderByStartedAtAsc(
                tenantId, workOrder.getId()))
                .anySatisfy(participation -> {
                    assertThat(participation.getOrgUnitId()).isEqualTo(targetOperator.getOrgUnitId());
                    assertThat(participation.getRelationType())
                            .isEqualTo(WorkOrderOrganizationRelationType.PENDING_TRANSFER_TARGET);
                    assertThat(participation.getActive()).isTrue();
                });
        assertThatThrownBy(() -> lifecycle.claim(requested.workOrderId(), requested.expectedWorkOrderVersion()))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        var accepted = transferService.accept(workOrder.getId(), requested.id(),
                new WorkOrderTransferDecisionRequestDTO(workOrder.getVersion(), "漳浦确认接收"));
        assertThat(accepted.status()).isEqualTo(WorkOrderOrganizationTransferStatus.ACCEPTED.name());

        WorkOrder moved = workOrderRepository.findByTenantIdAndId(tenantId, workOrder.getId()).orElseThrow();
        WorkOrderAssignment revoked = assignmentRepository.findById(assignment.getId()).orElseThrow();
        assertThat(moved.getOwnerOrgId()).isEqualTo(targetOperator.getOrgUnitId());
        assertThat(moved.getResponsibleOrgId()).isEqualTo(targetOperator.getOrgUnitId());
        assertThat(moved.getResponsibleDepartmentId()).isNull();
        assertThat(inQueue(moved, "CLAIMABLE")).isFalse(); // 仅有调拨权限，不能个人领取
        assertThat(inQueue(moved, "INCOMING_TRANSFER")).isFalse();
        assertThat(moved.getCurrentAssignment()).isNull();
        assertThat(moved.lifecycleStatus()).isEqualTo(WorkOrderStatus.SUBMITTED);
        assertThat(revoked.getState()).isEqualTo(AssignmentState.REVOKED);
        assertThat(revoked.getEndedAt()).isNotNull();
        assertThat(transferRepository.findById(requested.id()).orElseThrow().getStatus())
                .isEqualTo(WorkOrderOrganizationTransferStatus.ACCEPTED);
        assertThat(participationRepository.findByTenantIdAndWorkOrderIdOrderByStartedAtAsc(
                tenantId, workOrder.getId()))
                .anySatisfy(participation -> {
                    assertThat(participation.getOrgUnitId()).isEqualTo(sourceOperator.getOrgUnitId());
                    assertThat(participation.getRelationType()).isEqualTo(WorkOrderOrganizationRelationType.PREVIOUS_OWNER);
                    assertThat(participation.getActive()).isTrue();
                });

        authenticate(targetOperator, false, permission(moved.type()).viewPermission(), permission(moved.type()).claimPermission());
        assertThat(inQueue(moved, "CLAIMABLE")).isTrue();
        assertThat(accessPolicy.allowedActions(moved)).contains("CLAIM").doesNotContain("TRANSFER_CREATE", "ASSIGN");
        var claimed = lifecycle.claim(moved.getId(), moved.getVersion());
        assertThat(claimed.lifecycleStatus()).isEqualTo(WorkOrderStatus.IN_PROGRESS);
        assertThat(claimed.getCurrentAssignment().getAssignee().getId()).isEqualTo(targetOperator.getId());

        authenticateAdmin(sourceOperator, permission(WorkOrderType.NETWORK_FAULT).viewPermission());
        accessPolicy.requireReadAccess(moved);

        authenticateAdmin(targetOperator, permission(WorkOrderType.NETWORK_FAULT).viewPermission());
        accessPolicy.requireReadAccess(moved);

        authenticateAdmin(unrelatedOperator, permission(WorkOrderType.NETWORK_FAULT).viewPermission());
        assertThatThrownBy(() -> accessPolicy.requireReadAccess(moved))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("没有查看");
    }

    @Test
    void terminalWorkOrderCancelsPendingTransferAndRejectsAcceptance() {
        UUID tenantId = defaultTenantService.requireDefaultTenant().getId();
        User sourceOperator = userRepository.findByTenantIdAndUsername(tenantId, "nanjing").orElseThrow();
        User targetOperator = userRepository.findByTenantIdAndUsername(tenantId, "zhangpu").orElseThrow();
        WorkOrder workOrder = workOrder(sourceOperator);
        participationService.recordSubmitted(workOrder, sourceOperator.getId());

        authenticateAdmin(sourceOperator,
                permission(WorkOrderType.NETWORK_FAULT).viewPermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferCreatePermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferCancelPermission());
        var requested = transferService.request(workOrder.getId(), new WorkOrderTransferCreateRequestDTO(
                targetOperator.getOrgUnitId(), workOrder.getVersion(), "终态移交保护测试"));

        WorkOrder terminal = workOrderRepository.findByTenantIdAndId(tenantId, workOrder.getId()).orElseThrow();
        // Simulate an older node closing the order before cleanup.
        terminal.transitionTo(WorkOrderStatus.SUBMITTED);
        terminal.setClosedAt(LocalDateTime.now());
        terminal.transitionTo(WorkOrderStatus.PENDING_VERIFICATION);
        terminal.transitionTo(WorkOrderStatus.CLOSED);
        terminal = workOrderRepository.saveAndFlush(terminal);
        transferService.cancelPendingForTerminal(terminal, sourceOperator, "工单已闭环");

        assertThat(transferRepository.findById(requested.id()).orElseThrow().getStatus())
                .isEqualTo(WorkOrderOrganizationTransferStatus.CANCELLED);
        assertThat(participationRepository.findByTenantIdAndWorkOrderIdOrderByStartedAtAsc(tenantId, workOrder.getId()))
                .anySatisfy(participation -> {
                    assertThat(participation.getOrgUnitId()).isEqualTo(targetOperator.getOrgUnitId());
                    assertThat(participation.getRelationType())
                            .isEqualTo(WorkOrderOrganizationRelationType.PENDING_TRANSFER_TARGET);
                    assertThat(participation.getActive()).isFalse();
                });

        authenticateAdmin(targetOperator,
                permission(WorkOrderType.NETWORK_FAULT).viewPermission(),
                permission(WorkOrderType.NETWORK_FAULT).transferAcceptPermission());
        Long terminalVersion = terminal.getVersion();
        assertThatThrownBy(() -> transferService.accept(workOrder.getId(), requested.id(),
                new WorkOrderTransferDecisionRequestDTO(terminalVersion, "终态不应接收移交")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已闭环或已取消");

        WorkOrder unchanged = workOrderRepository.findByTenantIdAndId(tenantId, workOrder.getId()).orElseThrow();
        assertThat(unchanged.getOwnerOrgId()).isEqualTo(sourceOperator.getOrgUnitId());
        assertThat(unchanged.lifecycleStatus()).isEqualTo(WorkOrderStatus.CLOSED);
    }

    @Test
    void processingOrganizationRetainsScopedReadAccessWithoutChangingOwnership() {
        UUID tenantId = defaultTenantService.requireDefaultTenant().getId();
        User sourceOperator = userRepository.findByTenantIdAndUsername(tenantId, "nanjing").orElseThrow();
        User processingOperator = userRepository.findByTenantIdAndUsername(tenantId, "zhangpu").orElseThrow();
        WorkOrder workOrder = workOrder(sourceOperator);
        UUID originalOwnerOrgId = workOrder.getOwnerOrgId();
        UUID originalResponsibleOrgId = workOrder.getResponsibleOrgId();
        participationService.recordSubmitted(workOrder, sourceOperator.getId());
        participationService.recordProcessingOrganization(
                workOrder, processingOperator.getOrgUnitId(), processingOperator.getId(), "跨组织处理可见性");

        authenticateAdmin(processingOperator,
                permission(WorkOrderType.NETWORK_FAULT).viewPermission());
        accessPolicy.requireReadAccess(workOrder);

        assertThat(workOrder.getOwnerOrgId()).isEqualTo(originalOwnerOrgId);
        assertThat(workOrder.getResponsibleOrgId()).isEqualTo(originalResponsibleOrgId);
        assertThat(participationRepository.findByTenantIdAndWorkOrderIdOrderByStartedAtAsc(
                        tenantId, workOrder.getId()))
                .anySatisfy(participation -> {
                    assertThat(participation.getOrgUnitId()).isEqualTo(processingOperator.getOrgUnitId());
                    assertThat(participation.getRelationType())
                            .isEqualTo(WorkOrderOrganizationRelationType.PROCESSING);
                    assertThat(participation.getActive()).isTrue();
                });
    }

    @Test
    void completedResponseMustBeReturnedBeforeTransfer() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var origin = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var receiver = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var entry = permission(WorkOrderType.NETWORK_FAULT);
        var order = workOrder(origin);
        participationService.recordSubmitted(order, origin.getId());
        order.transitionTo(WorkOrderStatus.PENDING_VERIFICATION);
        workOrderRepository.saveAndFlush(order);
        authenticateAdmin(origin, entry.viewPermission(), entry.transferCreatePermission(), entry.reporterApprovePermission());
        assertThat(accessPolicy.hasActionAccess(order, com.pro.ereportbacken.security.WorkOrderAction.APPROVE_VERIFICATION)).isTrue();
        assertThat(accessPolicy.allowedActions(order)).doesNotContain("TRANSFER_CREATE");
        assertThatThrownBy(() -> transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                receiver.getOrgUnitId(), order.getVersion(), "已提交回单"))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void transferInboxAndDecisionsAreScopedAndRejectionAndCancellationRestoreAssignments() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var origin = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var receiver = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var unrelated = userRepository.findByTenantIdAndUsername(tenant, "xiangcheng").orElseThrow();
        var entry = permission(WorkOrderType.NETWORK_FAULT);
        String[] permissions = entry.transferCoordinatorPermissions().toArray(String[]::new);
        var order = workOrder(origin);
        participationService.recordSubmitted(order, origin.getId());
        var handler = assignment(order, origin);
        order.setCurrentAssignment(handler);
        order.transitionTo(WorkOrderStatus.IN_PROGRESS);
        order.transitionTo(WorkOrderStatus.ON_HOLD);
        workOrderRepository.saveAndFlush(order);
        var request = new WorkOrderTransferCreateRequestDTO(receiver.getOrgUnitId(), order.getVersion(), "调拨");
        authenticate(origin, false, permissions);
        assertThatThrownBy(transferService::targets).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> transferService.request(order.getId(), request)).isInstanceOf(AccessDeniedException.class);
        authenticateAdmin(origin, permissions);
        assertThatThrownBy(() -> accessPolicy.requireOrganizationAccess(order, WorkOrderAction.REASSIGN, receiver.getOrgUnitId()))
                .isInstanceOf(AccessDeniedException.class).hasMessageContaining("调拨");
        var first = transferService.request(order.getId(), request);
        assertThat(first.expectedWorkOrderVersion()).isGreaterThan(request.expectedWorkOrderVersion());
        assertThat(order.lifecycleStatus()).isEqualTo(WorkOrderStatus.PENDING_TRANSFER);
        assertThat(first.allowedActions()).containsExactly("CANCEL");
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isFalse();
        assertThat(inQueue(order, "CLAIMABLE")).isFalse();
        assertThatThrownBy(() -> transferService.request(order.getId(), request)).isInstanceOf(IllegalStateException.class);
        var decision = new WorkOrderTransferDecisionRequestDTO(order.getVersion(), "驳回原因");
        authenticate(origin, false, entry.resumePermission(), entry.transferCancelPermission());
        assertThat(accessPolicy.hasActionAccess(order, WorkOrderAction.RESUME)).isFalse();
        assertThatThrownBy(() -> transferService.cancel(order.getId(), first.id(), decision)).isInstanceOf(AccessDeniedException.class);
        authenticateAdmin(unrelated, permissions);
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isFalse();
        assertThatThrownBy(() -> transferService.reject(order.getId(), first.id(), decision)).isInstanceOf(AccessDeniedException.class);
        authenticate(receiver, false, permissions);
        assertThatThrownBy(() -> accessPolicy.requireReadAccess(order)).isInstanceOf(AccessDeniedException.class);
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isFalse();
        assertThatThrownBy(() -> transferService.accept(order.getId(), first.id(), decision)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> transferService.reject(order.getId(), first.id(), decision)).isInstanceOf(AccessDeniedException.class);
        authenticateAdmin(receiver, permissions);
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isTrue();
        assertThat(inQueue(order, "CLAIMABLE")).isTrue();
        assertThat(transferService.history(order.getId()).getFirst().allowedActions()).containsExactlyInAnyOrder("ACCEPT", "REJECT");
        assertThat(transferService.reject(order.getId(), first.id(), decision).status()).isEqualTo("REJECTED");
        assertThat(order.lifecycleStatus()).isEqualTo(WorkOrderStatus.ON_HOLD);
        assertThat(order.getCurrentAssignment()).isEqualTo(handler);
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isFalse();
        assertThatThrownBy(() -> accessPolicy.requireReadAccess(order)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> transferService.accept(order.getId(), first.id(), decision)).isInstanceOf(IllegalStateException.class);
        authenticateAdmin(origin, permissions);
        var next = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                receiver.getOrgUnitId(), order.getVersion(), "重新申请"));
        assertThat(transferService.cancel(order.getId(), next.id(),
                new WorkOrderTransferDecisionRequestDTO(order.getVersion(), "撤销")).status()).isEqualTo("CANCELLED");
        assertThat(order.lifecycleStatus()).isEqualTo(WorkOrderStatus.ON_HOLD);
        assertThat(order.getOwnerOrgId()).isEqualTo(origin.getOrgUnitId());
        assertThat(order.getCurrentAssignment()).isEqualTo(handler);
    }

    @Test
    void acceptedTransferShouldLeaveSourceWithHistoryOnly() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        var handler = assignment(order, src);
        order.setCurrentAssignment(handler);
        order.transitionTo(WorkOrderStatus.IN_PROGRESS);
        order.setAcceptedAt(handler.getAcceptedAt());
        workOrderRepository.saveAndFlush(order);
        var entry = permission(order.type());
        String[] perms = entry.transferCoordinatorPermissions().toArray(String[]::new);
        authenticateAdmin(src, perms);
        var transfer = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                dst.getOrgUnitId(), order.getVersion(), "测试"));
        authenticateAdmin(dst, perms);
        transferService.accept(order.getId(), transfer.id(), new WorkOrderTransferDecisionRequestDTO(
                order.getVersion(), "测试接收"));
        authenticateAdmin(src, perms);
        assertThat(inQueue(order, "CLAIMABLE")).isFalse();
        assertThat(accessPolicy.allowedActions(order)).isEmpty();
        authenticate(src, false, entry.viewPermission(), entry.withdrawPermission());
        assertThat(accessPolicy.allowedActions(order)).doesNotContain("WITHDRAW");
        assertThat(accessPolicy.allowedActionsByWorkOrderId(List.of(order)).get(order.getId())).doesNotContain("WITHDRAW");
        var cmd = new com.pro.ereportbacken.model.dto.ReasonedWorkOrderCommandDTO();
        cmd.setExpectedVersion(order.getVersion());
        cmd.setReason("归属切换后原提单人撤回校验");
        assertThatThrownBy(() -> lifecycle.cancel(order.getId(), cmd)).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void heldTransferPreservesUsedHoldBudget() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        var handler = assignment(order, src);
        order.setCurrentAssignment(handler);
        order.transitionTo(WorkOrderStatus.IN_PROGRESS);
        order.transitionTo(WorkOrderStatus.ON_HOLD);
        order.setSlaPausedAt(LocalDateTime.now().minusMinutes(5));
        order.setTotalHoldSeconds(10L);
        workOrderRepository.saveAndFlush(order);
        String[] perms = permission(order.type()).transferCoordinatorPermissions().toArray(String[]::new);
        authenticateAdmin(src, perms);
        var transfer = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                dst.getOrgUnitId(), order.getVersion(), "测试"));
        authenticateAdmin(dst, perms);
        transferService.accept(order.getId(), transfer.id(), new WorkOrderTransferDecisionRequestDTO(
                order.getVersion(), "测试接收"));
        assertThat(order.getSlaPausedAt()).isNull();
        assertThat(order.getTotalHoldSeconds()).isGreaterThanOrEqualTo(310L);
    }

    @Test
    void authorizedParentDecisionSeparation() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        var entry = permission(order.type());
        var root = defaultTenantService.requireRootOrgUnit(tenant);
        var city = new User();
        city.setUsername("reviewcity");
        city.setPhone("13000000999");
        city.setName("审计市管理员");
        city.setTenantId(tenant);
        city.setOrgUnitId(root.getId());
        city.setPassword("test");
        city = userRepository.saveAndFlush(city);
        authenticate(city, true, entry.transferCoordinatorPermissions().toArray(String[]::new));
        var transfer = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                dst.getOrgUnitId(), order.getVersion(), "市管理员申请"));
        assertThat(transfer.allowedActions()).containsExactly("CANCEL");
        assertThat(inQueue(order, "CLAIMABLE")).isFalse();
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isFalse();
        assertThat(transferService.history(order.getId()).getFirst().allowedActions()).containsExactly("CANCEL");
        assertThat(accessPolicy.hasActionAccess(order, WorkOrderAction.TRANSFER_ACCEPT)).isFalse();
        assertThat(accessPolicy.hasActionAccess(order, WorkOrderAction.TRANSFER_REJECT)).isFalse();
        var decision = new WorkOrderTransferDecisionRequestDTO(order.getVersion(), "自行确认");
        assertThatThrownBy(() -> transferService.accept(order.getId(), transfer.id(), decision))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> transferService.reject(order.getId(), transfer.id(), decision))
                .isInstanceOf(AccessDeniedException.class);
        authenticateAdmin(dst, entry.transferCoordinatorPermissions().toArray(String[]::new));
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isTrue();
        assertThat(transferService.accept(order.getId(), transfer.id(), decision).status()).isEqualTo("ACCEPTED");
    }

    @Test
    void legacyPendingAssignmentMustNotSubstituteForOrganizationAcceptance() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        grants.applyTemplateBaseline(dst, "PROFILE_NETWORK_FAULT_WORKER", "测试处理人");
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        WorkOrderAssignment a = new WorkOrderAssignment();
        a.setWorkOrder(order);
        a.setAssignedBy(src);
        a.setTenantId(tenant);
        a.setAssignee(dst);
        a.setResponsibleOrgId(dst.getOrgUnitId());
        a.setAssignedAt(LocalDateTime.now());
        a.setAssignmentType(AssignmentType.ASSIGN);
        a.setState(AssignmentState.PENDING_ACCEPTANCE);
        a.setActiveSlot(AssignmentSlot.PENDING);
        assignmentRepository.saveAndFlush(a);
        order.setPendingAssignment(a);
        workOrderRepository.saveAndFlush(order);
        baseline(dst);
        var cmd = new com.pro.ereportbacken.model.dto.AssignmentDecisionRequestDTO();
        cmd.setExpectedVersion(order.getVersion());
        assertThat(accessPolicy.allowedActions(order)).doesNotContain("ACCEPT_ASSIGNMENT").contains("REJECT_ASSIGNMENT");
        assertThatThrownBy(() -> lifecycle.acceptAssignment(order.getId(), a.getId(), cmd))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(a.isPending()).isTrue();
        cmd.setReason("跨组织旧派单退回");
        lifecycle.rejectAssignment(order.getId(), a.getId(), cmd);
        assertThat(order.getPendingAssignment()).isNull();
        assertThat(a.getState()).isEqualTo(AssignmentState.REJECTED);
    }

    @Test
    void transferHistoryFollowsHistoryPermission() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        var entry = permission(order.type());
        authenticateAdmin(src, entry.transferCoordinatorPermissions().toArray(String[]::new));
        var request = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                dst.getOrgUnitId(), order.getVersion(), "测试原因"));
        authenticateAdmin(dst, entry.transferCoordinatorPermissions().toArray(String[]::new));
        transferService.reject(order.getId(), request.id(), new WorkOrderTransferDecisionRequestDTO(
                order.getVersion(), "测试意见"));
        authenticate(src, false, entry.viewPermission(), entry.exportPermission());
        assertThat(accessPolicy.allowedViews(order)).containsExactly("DETAIL");
        assertThatThrownBy(() -> transferService.history(order.getId())).isInstanceOf(AccessDeniedException.class);
        assertThat(orders.getWorkOrderById(order.getId()).getOrganizationParticipations()).isEmpty();
        authenticate(src, false, entry.viewPermission(), entry.historyPermission());
        var visible = transferService.history(order.getId()).getFirst();
        assertThat(visible.decisionComment()).isEqualTo("测试意见");
        assertThat(visible.requestedByMembershipId()).isNull();
        assertThat(visible.decidedByMembershipId()).isNull();
        authenticate(src, false, entry.viewPermission(), entry.historyPermission(), entry.auditPermission());
        assertThat(transferService.history(order.getId()).getFirst().decidedByMembershipId()).isEqualTo(dst.getId());
    }

    @Test
    void baselineAdminTransferRoundTrip() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        grants.applyTemplateBaseline(src, "COUNTY_ADMINISTRATOR", "测试县管理员");
        grants.applyTemplateBaseline(dst, "COUNTY_ADMINISTRATOR", "测试县管理员");
        baseline(src);
        var transfer = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                dst.getOrgUnitId(), order.getVersion(), "基线管理员"));
        baseline(dst);
        assertThat(inQueue(order, "INCOMING_TRANSFER")).isTrue();
        transferService.accept(order.getId(), transfer.id(), new WorkOrderTransferDecisionRequestDTO(
                order.getVersion(), "基线管理员接收"));
        assertThat(order.getOwnerOrgId()).isEqualTo(dst.getOrgUnitId());
    }

    @Test
    void transferBackWithoutAnIndividualClaimDoesNotRestoreWithdrawal() {
        var tenant = defaultTenantService.requireDefaultTenant().getId();
        var src = userRepository.findByTenantIdAndUsername(tenant, "nanjing").orElseThrow();
        var dst = userRepository.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        var order = workOrder(src);
        participationService.recordSubmitted(order, src.getId());
        var entry = permission(order.type());
        String[] perms = entry.transferCoordinatorPermissions().toArray(String[]::new);
        authenticate(src, false, entry.withdrawPermission());
        assertThat(accessPolicy.allowedActions(order)).contains("WITHDRAW");
        authenticateAdmin(src, perms);
        for (User receiver : List.of(dst, src)) {
            var pending = transferService.request(order.getId(), new WorkOrderTransferCreateRequestDTO(
                    receiver.getOrgUnitId(), order.getVersion(), "跨县调拨"));
            authenticateAdmin(receiver, perms);
            transferService.accept(order.getId(), pending.id(), new WorkOrderTransferDecisionRequestDTO(
                    order.getVersion(), "接收"));
        }
        assertThat(order.getOwnerOrgId()).isEqualTo(src.getOrgUnitId());
        assertThat(order.getAcceptedAt()).isNull();
        authenticate(src, false, entry.withdrawPermission(), entry.viewPermission());
        assertThat(accessPolicy.allowedActions(order)).doesNotContain("WITHDRAW");
        assertThat(accessPolicy.allowedActionsByWorkOrderId(List.of(order)).get(order.getId())).doesNotContain("WITHDRAW");
    }

    private void baseline(User user) {
        var snapshot = snapshots.snapshot(user);
        TenantUserDetails principal = new TenantUserDetails(
                user.getId(), user.getTenantId(), user.getOrgUnitId(), user.getAuthorizationVersion(),
                user.getUsername(), user.getPassword(), true, List.of(), snapshot);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", principal.getAuthorities()));
    }

    private boolean inQueue(WorkOrder order, String queue) {
        var filter = new WorkOrderFilterDTO();
        filter.setQueues(Set.of(queue));
        filter.setSelectedWorkOrderIds(Set.of(order.getId()));
        return workOrderRepository.exists(WorkOrderSpecification.getWorkOrdersByCriteria(accessPolicy.applySearchScope(filter)));
    }

    private WorkOrder workOrder(User reporter) {
        WorkOrder workOrder = new WorkOrder();
        workOrder.setTenantId(reporter.getTenantId());
        workOrder.setReportingOrgId(reporter.getOrgUnitId());
        workOrder.setResponsibleOrgId(reporter.getOrgUnitId());
        workOrder.setOwnerOrgId(reporter.getOrgUnitId());
        workOrder.setWorkOrderNo("TRANSFER-" + UUID.randomUUID());
        workOrder.setLocation("跨组织移交测试地点");
        workOrder.setReason("验证完整移交");
        workOrder.setPhone(reporter.getPhone() == null ? "13900000000" : reporter.getPhone());
        workOrder.setContactPerson(reporter.getName() == null ? reporter.getUsername() : reporter.getName());
        workOrder.setReportType(WorkOrderType.NETWORK_FAULT);
        workOrder.setPriority(WorkOrderPriority.ROUTINE);
        workOrder.setSubmittedAt(LocalDateTime.now());
        workOrder.transitionTo(WorkOrderStatus.SUBMITTED);
        workOrder.setReportedBy(reporter);
        return workOrderRepository.saveAndFlush(workOrder);
    }

    private WorkOrderAssignment assignment(WorkOrder workOrder, User assignee) {
        WorkOrderAssignment assignment = new WorkOrderAssignment();
        assignment.setTenantId(workOrder.getTenantId());
        assignment.setWorkOrder(workOrder);
        assignment.setAssignee(assignee);
        assignment.setResponsibleOrgId(workOrder.getResponsibleOrgId());
        assignment.setAssignedBy(assignee);
        assignment.setAssignmentType(AssignmentType.CLAIM);
        assignment.setState(AssignmentState.ACCEPTED);
        assignment.setActiveSlot(AssignmentSlot.CURRENT);
        assignment.setAssignedAt(LocalDateTime.now());
        assignment.setAcceptedAt(assignment.getAssignedAt());
        return assignmentRepository.saveAndFlush(assignment);
    }

    private PermissionCatalog.WorkOrderEntry permission(WorkOrderType type) {
        return PermissionCatalog.requireWorkOrderEntry(type);
    }

    private void authenticateAdmin(User user, String... permissions) {
        authenticate(user, true, permissions);
    }

    private void authenticate(User user, boolean admin, String... permissions) {
        List<UserAuthorizationSnapshot.EffectivePermissionGrant> grants = Arrays.stream(permissions)
                .map(permission -> new UserAuthorizationSnapshot.EffectivePermissionGrant(
                        UUID.nameUUIDFromBytes(permission.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                        permission, false, null, null,
                        admin ? DataScope.ORGANIZATION_TREE : DataScope.LEGACY,
                        hierarchy.descendantIds(user.getTenantId(), user.getOrgUnitId()),
                        admin ? UserAuthorizationSnapshot.Origin.COMPANY_ADMINISTRATOR : UserAuthorizationSnapshot.Origin.OTHER))
                .toList();
        UserAuthorizationSnapshot snapshot = new UserAuthorizationSnapshot(
                user.getId(), user.getTenantId(), user.getOrgUnitId(), user.getAuthorizationVersion(),
                user.getUsername(), user.getSystemKey(), UserStatus.ACTIVE, grants);
        TenantUserDetails principal = new TenantUserDetails(
                user.getId(), user.getTenantId(), user.getOrgUnitId(), user.getAuthorizationVersion(),
                user.getUsername(), user.getPassword(), true, List.of(), snapshot);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, "", principal.getAuthorities()));
    }
}
