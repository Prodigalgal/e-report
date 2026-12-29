package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.dto.AuthorizationOperationRequestDTO;
import com.pro.ereportbacken.model.dto.AuthorizationPlanRequestDTO;
import com.pro.ereportbacken.model.dto.UserAdministrationUpdateRequestDTO;
import com.pro.ereportbacken.model.dto.UserDepartmentMoveRequestDTO;
import com.pro.ereportbacken.model.dto.UserUpdateRequestDTO;
import com.pro.ereportbacken.model.pojo.AuthorizationOperationType;
import com.pro.ereportbacken.model.pojo.Department;
import com.pro.ereportbacken.model.pojo.User;
import com.pro.ereportbacken.model.pojo.UserStatus;
import com.pro.ereportbacken.repository.DepartmentRepository;
import com.pro.ereportbacken.repository.UserRepository;
import com.pro.ereportbacken.security.AccountScopePolicy;
import com.pro.ereportbacken.security.DataScope;
import com.pro.ereportbacken.security.PermissionCatalog;
import com.pro.ereportbacken.security.TenantUserDetails;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.EffectivePermissionGrant;
import com.pro.ereportbacken.time.UtcTime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
class AccountScopeIntegrationTests {
    @Autowired private UserService users;
    @Autowired private UserRepository userRepository;
    @Autowired private DepartmentRepository departments;
    @Autowired private DefaultTenantService tenants;
    @Autowired private AuthorizationAdministrationService authorizations;

    private UUID tenant;
    private UUID org;
    private User inside;
    private User outside;
    private final String prefix = "scope-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() {
        tenant = tenants.requireDefaultTenant().getId();
        org = tenants.requireRootOrgUnit(tenant).getId();
        inside = member("inside");
        outside = member("outside");
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void filtersBeforeCountingAndNeverBorrowsTheScopeOfAnotherAction() {
        authenticate(
                departmentGrant(PermissionCatalog.USER_MANAGE_VIEW, inside),
                departmentGrant(PermissionCatalog.USER_MANAGE_CONTACT_UPDATE, outside),
                new EffectivePermissionGrant(UUID.randomUUID(), PermissionCatalog.USER_EXPORT_CREATE, false, null, null),
                new EffectivePermissionGrant(UUID.randomUUID(), PermissionCatalog.USER_MANAGE_VIEW,
                        false, null, UtcTime.now().minusHours(1), DataScope.ORGANIZATION, Set.of(org)));

        var page = PageRequest.of(0, 1);
        assertThat(users.findAllUsers(prefix, page).getTotalElements()).isEqualTo(1);
        assertThat(users.findAllUsersForExport(prefix, org, null, null, page, false))
                .extracting(User::getId).containsExactly(inside.getId());
        assertThat(users.findAllUsersForExport(prefix, org, outside.getDepartmentId(), null, page, false))
                .isEmpty();
        assertThat(users.findUserById(inside.getId()).getId()).isEqualTo(inside.getId());
        assertThatThrownBy(() -> users.findUserById(outside.getId())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> users.updateAdministration(outside.getId(),
                new UserAdministrationUpdateRequestDTO(null, null))).isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void separateNameAndContactScopesCannotBeCombinedToUpdateBothFields() {
        authenticate(new EffectivePermissionGrant(UUID.randomUUID(), PermissionCatalog.USER_MANAGE_VIEW,
                        false, null, null, DataScope.ORGANIZATION, Set.of(org)),
                departmentGrant(PermissionCatalog.USER_MANAGE_UPDATE_DETAILS, inside),
                departmentGrant(PermissionCatalog.USER_MANAGE_CONTACT_UPDATE, outside));

        var actions = users.managementCapabilities(inside).actions();
        assertThat(actions.get("UPDATE_DETAILS").allowed()).isTrue();
        assertThat(actions.get("UPDATE_CONTACT").allowed()).isFalse();
        UserUpdateRequestDTO request = new UserUpdateRequestDTO();
        request.setName("调整后的姓名");
        request.setPhone(inside.getPhone());
        request.setEmail("scoped@example.org");
        assertThatThrownBy(() -> users.updateUserDetails(inside.getId(), request))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(inside.getName()).isEqualTo("inside");
    }

    @Test
    void departmentMovesCheckBothTheSourceAndDestinationIncludingClear() {
        authenticate(new EffectivePermissionGrant(UUID.randomUUID(), PermissionCatalog.USER_MANAGE_VIEW,
                        false, null, null),
                departmentGrant(PermissionCatalog.USER_MANAGE_DEPARTMENT_MOVE, inside));
        assertThatThrownBy(() -> users.moveDepartment(inside.getId(),
                new UserDepartmentMoveRequestDTO(outside.getDepartmentId(), inside.getAuthorizationVersion())))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> users.moveDepartment(outside.getId(),
                new UserDepartmentMoveRequestDTO(inside.getDepartmentId(), outside.getAuthorizationVersion())))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> users.moveDepartment(inside.getId(),
                new UserDepartmentMoveRequestDTO(null, inside.getAuthorizationVersion())))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void grantsAreCheckedIndependentlyOfTheAuthorizationReadScope() {
        authenticate(departmentGrant(PermissionCatalog.USER_AUTHORIZATION_VIEW, inside),
                departmentGrant(PermissionCatalog.USER_AUTHORIZATION_GRANT, outside));
        assertThat(authorizations.view(inside.getId()).grants()).isEmpty();
        assertThatThrownBy(() -> authorizations.options(outside.getId())).isInstanceOf(AccessDeniedException.class);
        var request = new AuthorizationPlanRequestDTO(inside.getAuthorizationVersion(), List.of(
                new AuthorizationOperationRequestDTO(AuthorizationOperationType.GRANT_PERMISSION,
                        null, null, null, PermissionCatalog.NETWORK_FAULT_VIEW, null, null, false, "范围测试")));
        assertThatThrownBy(() -> authorizations.createPlan(inside.getId(), request))
                .isInstanceOf(AccessDeniedException.class).hasMessageContaining("未覆盖目标账号");
    }

    @Test
    void mergesSameActionSourcesButRejectsEmptyScopesAndUnrelatedTenant() {
        String permission = PermissionCatalog.USER_MANAGE_VIEW;
        var snapshot = authenticate(departmentGrant(permission, inside), departmentGrant(permission, outside));
        assertThat(users.findAllUsers(prefix, PageRequest.of(0, 1)).getTotalElements()).isEqualTo(2);
        User anotherTenant = new User();
        anotherTenant.setTenantId(UUID.randomUUID());
        anotherTenant.setDepartmentId(inside.getDepartmentId());
        anotherTenant.setOrgUnitId(org);
        assertThat(AccountScopePolicy.covers(snapshot, permission, anotherTenant)).isFalse();
        authenticate(new EffectivePermissionGrant(UUID.randomUUID(), permission,
                false, null, null, DataScope.DEPARTMENT, Set.of()));
        assertThat(users.findAllUsers(prefix, PageRequest.of(0, 1))).isEmpty();
    }

    private EffectivePermissionGrant departmentGrant(String permission, User user) {
        return new EffectivePermissionGrant(UUID.randomUUID(), permission, false,
                null, null, DataScope.DEPARTMENT, Set.of(user.getDepartmentId()));
    }

    private UserAuthorizationSnapshot authenticate(EffectivePermissionGrant... grants) {
        var snapshot = new UserAuthorizationSnapshot(UUID.randomUUID(), tenant, org, 1L,
                "scope-operator", null, UserStatus.ACTIVE, List.of(grants));
        var authorities = snapshot.authorities().stream().map(SimpleGrantedAuthority::new).toList();
        var principal = new TenantUserDetails(snapshot.membershipId(), tenant, org, 1L,
                snapshot.username(), "", true, authorities, snapshot);
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(principal, null, authorities));
        return snapshot;
    }

    private User member(String name) {
        Department department = new Department();
        department.setTenantId(tenant);
        department.setOrgUnitId(org);
        department.setCode(prefix + name);
        department.setName(name);
        department.setPath("/" + prefix + name + "/");
        departments.saveAndFlush(department);
        User user = new User();
        user.setTenantId(tenant);
        user.setOrgUnitId(org);
        user.setDepartmentId(department.getId());
        user.setUsername(prefix + name);
        user.setName(name);
        user.setPassword("test");
        user.setPhone("139" + String.format("%08d", Math.floorMod(UUID.randomUUID().hashCode(), 100_000_000)));
        return userRepository.saveAndFlush(user);
    }
}
