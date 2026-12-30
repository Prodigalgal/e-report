package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.dto.PositionDTO.*;
import com.pro.ereportbacken.model.dto.AuthorizationProfileRequestDTO;
import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.model.pojo.PositionAssignment.Kind;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.*;
import com.pro.ereportbacken.time.UtcTime;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import org.springframework.data.domain.PageRequest;

import static com.pro.ereportbacken.security.PermissionCatalog.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class PositionIntegrationTests {
    @Autowired PositionService service;
    @Autowired WorkOrderAccessPolicy accessPolicy;
    @Autowired DepartmentService departmentDirectory;
    @Autowired UserOrganizationMovePreviewService movePreview;
    @Autowired UserService userService;
    @Autowired PositionCatalog catalog;
    @Autowired AuthorizationProfileService profiles;
    @Autowired UserRepository users;
    @Autowired DepartmentRepository departments;
    @Autowired OrgUnitRepository organizations;
    @Autowired org.springframework.cache.CacheManager caches;
    @Autowired UserAuthorizationCache cache;
    @Autowired DefaultTenantService tenants;
    @Autowired PermissionGrantChainService chains;
    @Autowired PositionDiagnosisService diagnostics;
    @Autowired PositionAssignmentRepository records;
    UUID tenant, org, dept;
    User admin, manager, employee;
    PositionCatalog.Definition worker, viewer;

    @BeforeEach
    void setUp() {
        tenant = tenants.requireDefaultTenant().getId();
        org = tenants.requireRootOrgUnit(tenant).getId();
        dept = department();
        admin = user();
        manager = user();
        employee = user();
        worker = profile("PROFILE_NETWORK_FAULT_WORKER");
        viewer = profile("PROFILE_USER_VIEWER");
        var permissions = new HashSet<>(worker.permissions());
        permissions.addAll(List.of(USER_MANAGE_VIEW, USER_AUTHORIZATION_VIEW, USER_AUTHORIZATION_GRANT,
                USER_AUTHORIZATION_REVOKE, USER_AUTHORIZATION_ADJUST, AUTHORIZATION_TEMPLATE_APPLY,
                USER_AUTHORIZATION_GRANT_OPTION_ISSUE));
        permissions.forEach(p -> grant(admin, p, true));
        login(admin);
    }

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void rosterShowsOnlyCurrentAppointmentsToAuthorizedViewers() {
        var assignment = apply(employee, assign(worker, Kind.PRIMARY, "DEFAULT")).assignments().getFirst();
        apply(employee, new Command(Action.DELEGATE, null, worker.id(), Kind.DELEGATION,
                "DEPARTMENT", Set.of(), null, "委派", worker.version(), null));
        assertThat(roster()).containsExactly(worker.name());
        grant(manager, USER_MANAGE_VIEW, false);
        login(manager);
        assertThat(roster()).isNull();
        login(admin);
        apply(employee, revoke(assignment.id()));
        assertThat(roster()).isEmpty();
    }

    private List<String> roster() {
        return userService.findAllUserResponses(employee.getUsername(), org, UserStatus.ACTIVE,
                PageRequest.of(0, 10), false).getContent().getFirst().getPositionNames();
    }

    @Test
    void pinnedSourcesSurviveRevokingOneAndRejectStalePreview() {
        grant(employee, USER_MANAGE_VIEW, false);
        var command = assign(viewer, Kind.PRIMARY, "DEPARTMENT");
        UUID id = apply(employee, command).assignments().getFirst().id();
        assertThat(cache.get(tenant, employee.getId()).activeGrants(USER_MANAGE_VIEW, UtcTime.now())).hasSize(2);
        // 旧客户端传两次 PRIMARY 也只创建两个并列岗位。同岗位仍然拒绝重复。
        assertThat(apply(employee, assign(worker, Kind.PRIMARY, "DEFAULT")).assignments()).hasSize(2);
        assertThatThrownBy(() -> service.preview(employee.getId(), assign(worker, null, "DEFAULT")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("已存在");
        var revoke = revoke(id);
        var preview = service.preview(employee.getId(), revoke);
        assertThatThrownBy(() -> service.apply(employee.getId(), signed(command, preview.previewToken())))
                .isInstanceOf(IllegalArgumentException.class);
        apply(employee, revoke);
        assertThat(cache.get(tenant, employee.getId()).activeGrants(USER_MANAGE_VIEW, UtcTime.now()))
                .singleElement().satisfies(g -> assertThat(g.scope()).isEqualTo(DataScope.LEGACY));
        assertThat(records.findById(id).orElseThrow().getRevokedBy()).isEqualTo(admin.getId());
    }

    @Test
    void delegatedStaffingDoesNotGrantWorkerActionsAndRevokesDownstream() {
        grant(manager, USER_MANAGE_VIEW, false);
        grant(manager, USER_AUTHORIZATION_VIEW, false);
        var delegation = apply(manager, new Command(Action.DELEGATE, null, worker.id(), Kind.DELEGATION,
                "DEPARTMENT", Set.of(), null, "授权负责人", worker.version(), null)).assignments().getFirst();
        login(manager);
        assertThat(cache.snapshot(manager).authorities()).doesNotContain(NETWORK_FAULT_VIEW);
        assertThat(service.view(employee.getId()).options()).singleElement()
                .satisfies(opt -> assertThat(opt.canDelegate()).isFalse());
        assertThatThrownBy(() -> service.preview(employee.getId(), assign(worker, Kind.SECONDARY, "ORGANIZATION")))
                .isInstanceOf(AccessDeniedException.class);
        User other = user();
        other.setDepartmentId(department());
        users.saveAndFlush(other);
        assertThatThrownBy(() -> service.preview(other.getId(), assign(worker, Kind.SECONDARY, "DEPARTMENT")))
                .isInstanceOf(AccessDeniedException.class);
        apply(employee, assign(worker, Kind.SECONDARY, "DEPARTMENT"));
        assertThat(cache.get(tenant, employee.getId()).authorities()).contains(NETWORK_FAULT_VIEW);
        login(admin);
        var preview = service.preview(manager.getId(), revoke(delegation.id()));
        assertThat(preview.impacts()).anyMatch(m -> m.contains("1 条下游"));
        apply(manager, revoke(delegation.id()));
        assertThat(cache.get(tenant, employee.getId()).authorities()).doesNotContain(NETWORK_FAULT_VIEW);
    }

    @Test
    void diagnosisIsScopedAndMovingDepartmentSuspendsAssignment() {
        apply(employee, assign(viewer, Kind.SECONDARY, "DEPARTMENT"));
        assertThat(diagnostics.diagnose(employee.getId(), USER_MANAGE_VIEW, null, manager.getId()).allowed()).isTrue();
        manager.setDepartmentId(department());
        users.saveAndFlush(manager);
        assertThat(diagnostics.diagnose(employee.getId(), USER_MANAGE_VIEW, null, manager.getId()).allowed()).isFalse();
        employee.setDepartmentId(manager.getDepartmentId());
        users.saveAndFlush(employee);
        assertThat(cache.get(tenant, employee.getId()).authorities()).doesNotContain(USER_MANAGE_VIEW);
    }

    @Test
    void blocksWrongSelectionSelfAndTamperedPreview() {
        assertThatThrownBy(() -> service.preview(admin.getId(), assign(viewer, Kind.SECONDARY, "DEFAULT")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.preview(manager.getId(), assign(viewer, Kind.TEMPORARY, "DEFAULT")))
                .isInstanceOf(IllegalArgumentException.class);
        var original = assign(viewer, Kind.SECONDARY, "DEPARTMENT");
        String token = service.preview(manager.getId(), original).previewToken();
        assertThatThrownBy(() -> service.apply(manager.getId(), signed(assign(viewer, Kind.SECONDARY, "ORGANIZATION"), token)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(service.view(manager.getId()).assignments()).isEmpty();
    }

    @Test
    void departmentManagersAreScopedAndNotLegacyTemplates() {
        var residential = profile("RESIDENTIAL_NETWORK_MAINTENANCE_ADMINISTRATOR");
        assertThat(residential.permissions()).noneMatch(p -> p.endsWith(":claim") || p.endsWith(":response:submit"));
        assertThat(PositionCatalog.scopeFor(residential, USER_MANAGE_VIEW, "DEFAULT")).isEqualTo(DataScope.DEPARTMENT_TREE);
        assertThat(PositionCatalog.scopeFor(residential, NETWORK_FAULT_VIEW, "DEFAULT"))
                .isEqualTo(DataScope.REPORTING_DEPARTMENT);
        assertThat(profile("CMCC_TIETONG_ADMINISTRATOR").permissions()).contains("work-order:box-door-open:claim");
        assertThat(PositionCatalog.scopeFor(profile("NETWORK_DEPARTMENT_ADMINISTRATOR"), USER_MANAGE_VIEW, "DEFAULT"))
                .isEqualTo(DataScope.ORGANIZATION);
        assertThat(BuiltInAuthorizationProfileCatalog.templates(false)).noneMatch(t -> t.code().equals(residential.code()));
    }

    @Test
    void actionOverridesCannotBeSwappedAfterPreviewAndRemainPairedWithScope() {
        var selected = new Command(Action.ASSIGN, null, worker.id(), Kind.TEMPORARY, "ORGANIZATION",
                Set.of(), UtcTime.now().plusDays(3), "临时接班", worker.version(), null,
                Map.of(NETWORK_FAULT_VIEW, "DEPARTMENT"));
        var review = service.preview(employee.getId(), selected);
        assertThat(review.sources()).filteredOn(source -> NETWORK_FAULT_VIEW.equals(source.permissionName()))
                .singleElement().satisfies(source -> assertThat(source.scope()).isEqualTo("DEPARTMENT"));
        var tampered = new Command(Action.ASSIGN, null, worker.id(), Kind.TEMPORARY, "ORGANIZATION",
                Set.of(), selected.expiresAt(), "临时接班", worker.version(), review.previewToken(), Map.of());
        assertThatThrownBy(() -> service.apply(employee.getId(), tampered)).isInstanceOf(IllegalArgumentException.class);
        service.apply(employee.getId(), signed(selected, review.previewToken()));
        assertThat(cache.snapshot(employee).activeGrants(NETWORK_FAULT_VIEW, UtcTime.now()))
                .singleElement().satisfies(g -> assertThat(g.scopeIds()).containsExactly(dept));
        assertThat(cache.snapshot(employee).activeGrants(NETWORK_FAULT_VIEW, UtcTime.now().plusDays(4))).isEmpty();
    }

    @Test
    void ordinaryAdministratorCanAppointARealManagerWithoutFlatteningItsRules() {
        var profile = profile("RESIDENTIAL_NETWORK_MAINTENANCE_ADMINISTRATOR");
        var residential = departments.findById(dept).orElseThrow();
        residential.setCode("RESIDENTIAL_NETWORK_MAINTENANCE");
        departments.saveAndFlush(residential);
        var existing = cache.snapshot(admin).authorities();
        profile.permissions().stream().filter(p -> !existing.contains(p)).forEach(p -> grant(admin, p, true));
        login(admin);
        apply(manager, assign(profile, Kind.PRIMARY, "DEFAULT"));
        var snapshot = cache.get(tenant, manager.getId());
        assertThat(snapshot.authorities()).contains(USER_MANAGE_VIEW, USER_AUTHORIZATION_VIEW, NETWORK_FAULT_VIEW);
        assertThat(snapshot.grants()).noneMatch(UserAuthorizationSnapshot.EffectivePermissionGrant::grantOption);
        assertThat(AccountScopePolicy.covers(snapshot, USER_MANAGE_VIEW, employee)).isTrue();
        employee.setDepartmentId(department());
        assertThat(AccountScopePolicy.covers(snapshot, USER_MANAGE_VIEW, employee)).isFalse();
    }

    @Test
    void companyPositionsRequireManualAssignmentAndCannotCrossOrganizationLevels() {
        var city = profile("CITY_COMPANY_ADMINISTRATOR");
        var county = profile("COUNTY_COMPANY_ADMINISTRATOR");
        assertThat(city.permissions()).contains(USER_MANAGE_VIEW, USER_AUTHORIZATION_VIEW, NETWORK_FAULT_VIEW)
                .doesNotContain(USER_AUTHORIZATION_GRANT_OPTION_ISSUE, USER_MANAGE_RESET_PASSWORD, USER_AUTHORIZATION_GRANT);
        assertThat(county.permissions()).containsExactlyElementsOf(city.permissions());
        authorizePositions(city, county);
        var directory = caches.getCache(com.pro.ereportbacken.config.CacheNames.ORGANIZATION_DIRECTORY);
        var lower = new OrgUnit();
        lower.setTenantId(tenant);
        lower.setParentId(org);
        lower.setCode("county-" + System.nanoTime());
        lower.setName("测试县公司");
        lower.setUnitType(OrgUnitType.COUNTY);
        lower.setPath(tenants.requireRootOrgUnit(tenant).getPath() + lower.getCode() + "/");
        organizations.saveAndFlush(lower);
        directory.evict(tenant.toString());
        try {
            var d = departments.findById(dept).orElseThrow();
            d.setCode("NETWORK_DEPARTMENT");
            d.setOrgUnitId(lower.getId());
            departments.saveAndFlush(d);
            employee.setOrgUnitId(lower.getId());
            manager.setDepartmentId(null);
            users.saveAndFlush(manager);
            users.saveAndFlush(employee);
            var view = service.view(employee.getId());
            assertThat(view.assignments()).isEmpty();
            assertThat(view.options()).extracting(Option::displayName).contains("县公司管理员").doesNotContain("市公司管理员");
            assertThat(service.view(manager.getId()).options()).extracting(Option::displayName)
                    .contains("市公司管理员").doesNotContain("县公司管理员");
            assertThatThrownBy(() -> service.preview(employee.getId(), assign(city, null, "DEFAULT")))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> service.preview(employee.getId(), assign(county, null, "ORGANIZATION_TREE")))
                    .isInstanceOf(AccessDeniedException.class);
            var assignment = apply(employee, assign(county, null, "DEFAULT")).assignments().getFirst();
            assertThat(assignment.active()).isTrue();
            var countySnapshot = cache.snapshot(employee);
            assertThat(county.version()).isEqualTo(2);
            assertThat(countySnapshot.activeGrants(requireWorkOrderEntry(WorkOrderType.NETWORK_FAULT).transferCreatePermission(), UtcTime.now()))
                    .singleElement().satisfies(g -> assertThat(g.origin()).isEqualTo(UserAuthorizationSnapshot.Origin.COMPANY_ADMINISTRATOR));
            assertThat(AccountScopePolicy.covers(countySnapshot, USER_MANAGE_VIEW, manager)).isFalse();
            assertThat(countySnapshot.activeGrants(NETWORK_FAULT_VIEW, UtcTime.now())).singleElement()
                    .satisfies(g -> assertThat(g.scopeIds()).containsExactly(lower.getId()));
            apply(manager, assign(city, null, "DEFAULT"));
            assertThat(AccountScopePolicy.covers(cache.snapshot(manager), USER_MANAGE_VIEW, employee)).isTrue();
            apply(employee, revoke(assignment.id()));
            assertThat(service.view(employee.getId()).assignments()).isEmpty();
        } finally {
            directory.evict(tenant.toString());
        }
    }

    @Test
    void installerCannotDispatchEvenWithResidualGrantsButExplicitDispatcherCanDispatchLocally() {
        var installer = profile("INSTALLATION_WORKER");
        var dispatcher = profile("ALL_DISPATCHERS");
        authorizePositions(installer, dispatcher);
        var entry = requireWorkOrderEntry(WorkOrderType.BOX_DOOR_OPEN);
        grant(employee, entry.assignmentCreatePermission(), false);
        grant(employee, entry.assignmentReassignPermission(), false);
        grant(employee, entry.transferCreatePermission(), false);
        apply(employee, assign(installer, null, "DEFAULT"));
        var order = new WorkOrder();
        order.setTenantId(tenant);
        order.setOwnerOrgId(org);
        order.setResponsibleOrgId(org);
        order.setReportType(entry.type());
        order.setId(UUID.randomUUID());
        login(employee);
        assertThat(accessPolicy.allowedActions(order)).doesNotContain("ASSIGN", "REASSIGN", "TRANSFER_CREATE");
        for (var action : List.of(WorkOrderAction.CREATE_ASSIGNMENT, WorkOrderAction.REASSIGN, WorkOrderAction.TRANSFER_CREATE))
            assertThatThrownBy(() -> accessPolicy.requireActionAccess(order, action)).isInstanceOf(AccessDeniedException.class);
        assertThat(accessPolicy.canAssignTo(order, WorkOrderAction.CREATE_ASSIGNMENT, manager, dept)).isFalse();
        login(admin);
        apply(employee, assign(dispatcher, null, "DEFAULT"));
        login(employee);
        assertThat(accessPolicy.canAssignTo(order, WorkOrderAction.CREATE_ASSIGNMENT, manager, dept)).isTrue();
        assertThat(accessPolicy.allowedActions(order)).contains("ASSIGN").doesNotContain("TRANSFER_CREATE");
        var county = users.findByTenantIdAndUsername(tenant, "zhangpu").orElseThrow();
        assertThat(accessPolicy.canAssignTo(order, WorkOrderAction.REASSIGN, county, null)).isFalse();
        assertThatThrownBy(() -> accessPolicy.requireOrganizationAccess(order, WorkOrderAction.REASSIGN, county.getOrgUnitId()))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void fieldRolesSeparateReportedAndHandledOrdersAndDoNotGrantAdministration() {
        var installer = profile("INSTALLATION_WORKER");
        var maintainer = profile("MAINTENANCE_WORKER");
        authorizePositions(installer, maintainer);
        assertThat(service.view(employee.getId()).options()).extracting(Option::displayName).contains("装维人员", "维护人员");
        for (var role : List.of(installer, maintainer)) {
            assertThat(role.permissions()).allMatch(p -> p.startsWith("work-order:"))
                    .noneMatch(p -> p.endsWith(":assignment:create") || p.endsWith(":assignment:reassign")
                            || p.contains(":transfer:") || p.endsWith(":verification:approve")
                            || p.endsWith(":cancel") || p.endsWith(":export"));
            assertThat(role.delegable()).isFalse();
            assertThat(role.scopes()).containsExactly("DEFAULT");
        }
        assertThat(installer.permissions()).contains("work-order:box-door-open:claim", "work-order:network-fault:report")
                .doesNotContain("work-order:network-fault:claim");
        assertThat(maintainer.permissions()).contains("work-order:network-fault:claim", "work-order:box-door-open:report")
                .doesNotContain("work-order:box-door-open:claim");
        apply(employee, assign(installer, null, "DEFAULT"));
        apply(employee, assign(maintainer, null, "DEFAULT"));
        var snapshot = cache.snapshot(employee);
        assertThat(snapshot.activeGrants(NETWORK_FAULT_VIEW, UtcTime.now()))
                .extracting(UserAuthorizationSnapshot.EffectivePermissionGrant::scope)
                .containsExactlyInAnyOrder(DataScope.REPORTER, DataScope.COLLABORATION);
        assertThat(PositionCatalog.scopeFor(installer, "work-order:box-door-open:response:submit", "DEFAULT"))
                .isEqualTo(DataScope.PARTICIPANT);
        assertThat(PositionCatalog.scopeFor(maintainer, BOX_DOOR_OPEN_VIEW, "DEFAULT")).isEqualTo(DataScope.REPORTER);
        assertThat(PositionCatalog.scopeFor(maintainer, "work-order:damaged-box-replacement:view", "DEFAULT"))
                .isEqualTo(DataScope.COLLABORATION);
    }

    @Test
    void departmentManagerSelectionAndSubmissionBothCheckTheDepartment() {
        var tie = profile("CMCC_TIETONG_ADMINISTRATOR");
        var residential = profile("RESIDENTIAL_NETWORK_MAINTENANCE_ADMINISTRATOR");
        authorizePositions(tie, residential);
        var department = departments.findById(dept).orElseThrow();
        department.setCode("CMCC_TIETONG");
        departments.saveAndFlush(department);
        assertThat(service.view(manager.getId()).options()).extracting(Option::displayName)
                .contains("铁通管理员").doesNotContain("驻地网管理员");
        assertThatThrownBy(() -> service.preview(manager.getId(), assign(residential, null, "DEFAULT")))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(apply(manager, assign(tie, null, "DEFAULT")).assignments().getFirst().active()).isTrue();
        department.setCode("RESIDENTIAL_NETWORK_MAINTENANCE");
        departments.saveAndFlush(department);
        assertThat(service.view(manager.getId()).assignments().getFirst().active()).isFalse();
        assertThat(cache.snapshot(manager).authorities()).doesNotContain(USER_AUTHORIZATION_VIEW);
    }

    @Test
    void reportingIsPersonalForDirectAssignmentAndDelegationEvenForOldDepartmentRules() {
        var reporter = profile("ALL_REPORTERS");
        authorizePositions(reporter);
        assertThat(reporter.actionScopes(NETWORK_FAULT_VIEW)).isEmpty();
        var broaden = new Command(Action.ASSIGN, null, reporter.id(), null, "DEFAULT", Set.of(), null,
                "提单", reporter.version(), null, Map.of(NETWORK_FAULT_VIEW, "ORGANIZATION"));
        assertThatThrownBy(() -> service.preview(employee.getId(), broaden)).isInstanceOf(AccessDeniedException.class);
        grant(manager, USER_MANAGE_VIEW, false);
        grant(manager, USER_AUTHORIZATION_VIEW, false);
        var delegated = apply(manager, new Command(Action.DELEGATE, null, reporter.id(), null, "DEPARTMENT",
                Set.of(), null, "委派", reporter.version(), null)).assignments().getFirst();
        var parent = records.findById(delegated.id()).orElseThrow();
        assertThat(parent.getRules()).allMatch(rule -> rule.getDataScope() == DataScope.REPORTER);
        // 旧版委派把查看来源记为部门，解析时也必须约束为本人。
        parent.getRules().replaceAll(rule -> rule.getPermissionName().endsWith(":view")
                ? new PositionAssignment.Rule(rule.getPermissionName(), DataScope.DEPARTMENT, rule.getSourceGrantId()) : rule);
        records.saveAndFlush(parent);
        login(manager);
        apply(employee, assign(reporter, null, "DEPARTMENT"));
        assertThat(cache.snapshot(employee).activeGrants(NETWORK_FAULT_VIEW, UtcTime.now())).singleElement()
                .satisfies(grant -> {
                    assertThat(grant.scope()).isEqualTo(DataScope.REPORTER);
                    assertThat(grant.scopeIds()).containsExactly(employee.getId());
                });
    }


    @Test
    void allRevocablePermissionsStayRevokedAfterMove() {
        var lower = countyUnder(tenants.requireRootOrgUnit(tenant));
        clearDirectory();
        try {
            grant(admin, USER_MANAGE_ORGANIZATION_MOVE, true);
            var first = user();
            var pass = chains.issueRootGrant(tenant, first.getId(), NETWORK_FAULT_VIEW, true, GrantIssuerType.MIGRATION, null, "基线");
            var link = chains.issueChildGrant(tenant, first.getId(), manager.getId(), NETWORK_FAULT_VIEW, null, null, true, "上游");
            var leaf = chains.issueChildGrant(tenant, manager.getId(), employee.getId(), NETWORK_FAULT_VIEW, null, null, false, "下游");
            chains.revoke(tenant, pass.getId(), admin.getId(), "上游失效");
            assertThat(leaf.getStatus()).isEqualTo(PermissionGrantStatus.SUSPENDED_UPSTREAM);
            login(admin);
            var remove = new com.pro.ereportbacken.model.dto.UserOrganizationMovePreviewRequestDTO(lower.getId(),
                    UserOrganizationMoveStrategy.REVOKE_ALL, employee.getAuthorizationVersion());
            var preview = movePreview.preview(employee.getId(), remove).authorization();
            assertThat(preview.afterActiveGrantCount()).isEqualTo(preview.beforeActiveGrantCount());
            assertThat(preview.changes()).hasSize(1);
            userService.moveOrganization(employee.getId(), remove);
            assertThat(leaf.getStatus()).isEqualTo(PermissionGrantStatus.REVOKED);
            var source = chains.effectiveGrants(tenant, admin.getId(), UtcTime.now()).stream()
                    .filter(g -> g.getPermissionId().equals(leaf.getPermissionId())).findFirst().orElseThrow();
            chains.reattachSubtree(tenant, link.getId(), source.getId(), admin.getId(), "上游恢复");
            assertThat(leaf.getStatus()).isEqualTo(PermissionGrantStatus.REVOKED);
        } finally {
            clearDirectory();
        }
    }

    private OrgUnit countyUnder(OrgUnit parent) {
        var county = new OrgUnit();
        county.setTenantId(tenant);
        county.setParentId(parent.getId());
        county.setCode("audit-" + System.nanoTime());
        county.setName(county.getCode());
        county.setUnitType(OrgUnitType.COUNTY);
        county.setPath(parent.getPath() + county.getCode() + "/");
        return organizations.saveAndFlush(county);
    }

    private void clearDirectory() {
        caches.getCache(com.pro.ereportbacken.config.CacheNames.ORGANIZATION_DIRECTORY).evict(tenant.toString());
    }

    @Test
    void countyDirectoryHonorsOrganizationScopeAndIndependentLegacyView() {
        var county = countyUnder(tenants.requireRootOrgUnit(tenant));
        var lower = countyUnder(county);
        clearDirectory();
        try {
            var role = profile("COUNTY_COMPANY_ADMINISTRATOR");
            authorizePositions(role);
            for (var unit : List.of(county, lower)) {
                var dep = departments.findById(department()).orElseThrow();
                dep.setOrgUnitId(unit.getId());
                departments.saveAndFlush(dep);
            }
            manager.setDepartmentId(null);
            manager.setOrgUnitId(county.getId());
            users.saveAndFlush(manager);
            apply(manager, assign(role, null, "DEFAULT"));
            login(manager);
            assertThat(departmentDirectory.findAccessible()).extracting(d -> d.orgUnitId()).containsOnly(county.getId());
            grant(manager, DEPARTMENT_VIEW, false);
            login(manager);
            assertThat(departmentDirectory.findAccessible()).extracting(d -> d.orgUnitId())
                    .containsOnly(county.getId(), lower.getId());
        } finally {
            clearDirectory();
        }
    }

    @Test
    void suspendedOrganizationIsExcludedFromTreeAndPausesSpecificSelectionUntilRestored() {
        var lower = countyUnder(tenants.requireRootOrgUnit(tenant));
        clearDirectory();
        try {
            apply(employee, new Command(Action.ASSIGN, null, viewer.id(), null, "SPECIFIED_ORGANIZATIONS",
                    Set.of(lower.getId()), null, "选定组织", viewer.version(), null));
            apply(manager, assign(viewer, null, "ORGANIZATION_TREE"));
            assertThat(cache.snapshot(employee).authorities()).contains(USER_MANAGE_VIEW);
            lower.setStatus(TenantStatus.SUSPENDED);
            organizations.saveAndFlush(lower);
            clearDirectory();
            assertThat(cache.snapshot(employee).authorities()).doesNotContain(USER_MANAGE_VIEW);
            assertThat(cache.snapshot(manager).activeGrants(USER_MANAGE_VIEW, UtcTime.now())).singleElement()
                    .satisfies(g -> assertThat(g.scopeIds()).contains(org).doesNotContain(lower.getId()));
            lower.setStatus(TenantStatus.ACTIVE);
            organizations.saveAndFlush(lower);
            clearDirectory();
            assertThat(cache.snapshot(employee).authorities()).contains(USER_MANAGE_VIEW);
        } finally {
            clearDirectory();
        }
    }

    @Test
    void moveRevokeAllRemovesEvenSuspendedPositionsAndDelegationsIncludingDownstream() {
        var lower = countyUnder(tenants.requireRootOrgUnit(tenant));
        clearDirectory();
        try {
            grant(admin, USER_MANAGE_ORGANIZATION_MOVE, true);
            grant(manager, USER_AUTHORIZATION_VIEW, false);
            login(admin);
            apply(manager, assign(viewer, null, "DEPARTMENT"));
            apply(manager, new Command(Action.DELEGATE, null, worker.id(), null, "DEPARTMENT",
                    Set.of(), null, "委派", worker.version(), null));
            login(manager);
            apply(employee, assign(worker, null, "DEPARTMENT"));
            login(admin);
            var keep = new com.pro.ereportbacken.model.dto.UserOrganizationMovePreviewRequestDTO(lower.getId(),
                    UserOrganizationMoveStrategy.KEEP, manager.getAuthorizationVersion());
            assertThat(movePreview.preview(manager.getId(), keep).notices()).anyMatch(n ->
                    n.code().equals("POSITION_MOVE_IMPACT") && n.detail().contains("1 条下游") && n.detail().contains("暂停"));
            userService.moveOrganization(manager.getId(), keep);
            assertThat(cache.snapshot(employee).authorities()).doesNotContain(NETWORK_FAULT_VIEW);
            var remove = new com.pro.ereportbacken.model.dto.UserOrganizationMovePreviewRequestDTO(org,
                    UserOrganizationMoveStrategy.REVOKE_ALL, manager.getAuthorizationVersion());
            assertThat(movePreview.preview(manager.getId(), remove).notices()).anyMatch(n ->
                    n.code().equals("POSITION_MOVE_IMPACT") && n.detail().contains("不会自动恢复"));
            userService.moveOrganization(manager.getId(), remove);
            manager.setDepartmentId(dept);
            users.saveAndFlush(manager);
            assertThat(service.view(manager.getId()).assignments()).isEmpty();
            assertThat(service.view(employee.getId()).assignments()).isEmpty();
            assertThat(cache.snapshot(employee).authorities()).doesNotContain(NETWORK_FAULT_VIEW);
        } finally {
            clearDirectory();
        }
    }

    private void authorizePositions(PositionCatalog.Definition... profiles) {
        var existing = cache.snapshot(admin).authorities();
        Arrays.stream(profiles).flatMap(p -> p.permissions().stream()).distinct()
                .filter(p -> !existing.contains(p)).forEach(p -> grant(admin, p, true));
        login(admin);
    }

    @Test
    void publishedRevisionDoesNotChangeAppointmentsUntilReviewedUpgrade() {
        var read = new AuthorizationProfileRequestDTO.Rule(USER_MANAGE_VIEW);
        var second = new AuthorizationProfileRequestDTO.Rule(NETWORK_FAULT_VIEW);
        var created = profiles.createDraft(new AuthorizationProfileRequestDTO("POSITION_REVISION", "试点岗位",
                null, List.of(read), "首次发布"));
        profiles.publish(created.id());
        var initial = apply(employee, assign(profile("POSITION_REVISION"), Kind.PRIMARY, "DEPARTMENT"));
        profiles.updateDraft(created.id(), new AuthorizationProfileRequestDTO("POSITION_REVISION", "试点岗位",
                null, List.of(read, second), "追加查看"));
        profiles.publish(created.id());
        assertThat(cache.snapshot(employee).authorities()).doesNotContain(NETWORK_FAULT_VIEW);
        var current = service.view(employee.getId()).assignments().getFirst();
        assertThat(current.upgradeAvailable()).isTrue();
        var upgraded = apply(employee, new Command(Action.UPGRADE, initial.assignments().getFirst().id(), null,
                null, null, null, null, "确认升级", 2, null));
        assertThat(upgraded.assignments()).singleElement().satisfies(row -> assertThat(row.version()).isEqualTo(2));
        assertThat(cache.snapshot(employee).authorities()).contains(NETWORK_FAULT_VIEW);
    }

    private Command assign(PositionCatalog.Definition profile, Kind kind, String scope) {
        return new Command(Action.ASSIGN, null, profile.id(), kind, scope, Set.of(), null, "任职", profile.version(), null);
    }
    private Command revoke(UUID id) {
        return new Command(Action.REVOKE, id, null, null, null, null, null, "撤销", null, null);
    }
    private Command signed(Command c, String token) {
        return new Command(c.action(), c.assignmentId(), c.profileId(), c.kind(), c.scope(),
                c.scopeIds(), c.expiresAt(), c.reason(), c.expectedVersion(), token, c.actionScopes());
    }
    private View apply(User target, Command cmd) {
        var preview = service.preview(target.getId(), cmd);
        return service.apply(target.getId(), signed(cmd, preview.previewToken()));
    }
    private PositionCatalog.Definition profile(String code) {
        return catalog.available(tenant).stream().filter(p -> code.equals(p.code())).findFirst().orElseThrow();
    }
    private void grant(User user, String name, boolean option) {
        chains.issueRootGrant(tenant, user.getId(), name, option, GrantIssuerType.SYSTEM_ROOT, null, "集成测试");
    }
    private UUID department() {
        Department d = new Department();
        d.setTenantId(tenant);
        d.setOrgUnitId(org);
        d.setCode("dept-" + System.nanoTime());
        d.setPath("/" + d.getCode() + "/");
        d.setName(d.getCode());
        return departments.saveAndFlush(d).getId();
    }
    private User user() {
        User u = new User();
        u.setTenantId(tenant);
        u.setOrgUnitId(org);
        u.setDepartmentId(dept);
        u.setName("岗位测试");
        u.setUsername("pos-" + System.nanoTime());
        u.setPhone("139" + String.format("%08d", Math.floorMod(UUID.randomUUID().hashCode(), 100_000_000)));
        u.setPassword("test");
        return users.saveAndFlush(u);
    }
    private void login(User user) {
        var snapshot = cache.snapshot(user);
        var permissions = snapshot.authorities().stream().map(SimpleGrantedAuthority::new).toList();
        var principal = new TenantUserDetails(user.getId(), tenant, user.getOrgUnitId(), user.getAuthorizationVersion(),
                user.getUsername(), "", true, permissions, snapshot);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, permissions));
    }
}
