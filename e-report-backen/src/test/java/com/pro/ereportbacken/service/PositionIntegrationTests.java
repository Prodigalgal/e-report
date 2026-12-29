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
    @Autowired UserService userService;
    @Autowired PositionCatalog catalog;
    @Autowired AuthorizationProfileService profiles;
    @Autowired UserRepository users;
    @Autowired DepartmentRepository departments;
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
        assertThatThrownBy(() -> service.preview(employee.getId(), assign(worker, Kind.PRIMARY, "DEFAULT")))
                .isInstanceOf(IllegalArgumentException.class);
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
        var principal = new TenantUserDetails(user.getId(), tenant, org, user.getAuthorizationVersion(),
                user.getUsername(), "", true, permissions, snapshot);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, permissions));
    }
}
