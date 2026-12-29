package com.pro.ereportbacken.security;

import com.pro.ereportbacken.model.pojo.User;
import com.pro.ereportbacken.time.UtcTime;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * 组织管理边界内，按单个动作合并有效来源。LEGACY 仍受调用方的组织树校验约束。
 * 列表、导出和单对象访问使用同一份已解析范围，避免分页后过滤或借用其他动作的范围。
 */
public final class AccountScopePolicy {
    private AccountScopePolicy() {
    }

    public static boolean covers(UserAuthorizationSnapshot snapshot, String permission, User target) {
        return snapshot != null && target != null && resolve(snapshot, permission).contains(
                target.getTenantId(), target.getId(), target.getOrgUnitId(), target.getDepartmentId());
    }

    public static void requireIfAuthenticated(String permission, User target) {
        requireIfAuthenticated(permission, target.getTenantId(), target.getId(),
                target.getOrgUnitId(), target.getDepartmentId());
    }

    public static void requireIfAuthenticated(String permission, UUID tenantId, UUID membershipId,
                                              UUID orgUnitId, UUID departmentId) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof TenantUserDetails principal)) {
            // 与组织服务保持一致，允许系统初始化等无租户主体的内部操作。
            return;
        }
        UserAuthorizationSnapshot snapshot = principal.authorizationSnapshot();
        if (snapshot == null || !resolve(snapshot, permission).contains(
                tenantId, membershipId, orgUnitId, departmentId)) {
            throw new AccessDeniedException("权限「" + permission + "」未覆盖目标账号或所在部门。");
        }
    }

    public static Specification<User> currentSpecification(String permission) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof TenantUserDetails principal)
                || principal.authorizationSnapshot() == null) {
            throw new AccessDeniedException("当前授权快照不可用。");
        }
        Resolved scope = resolve(principal.authorizationSnapshot(), permission);
        return (root, query, cb) -> {
            Predicate tenant = cb.equal(root.get("tenantId"), scope.tenantId());
            if (scope.legacy()) return tenant;
            var alternatives = new ArrayList<Predicate>();
            if (scope.selfId() != null) alternatives.add(cb.equal(root.get("id"), scope.selfId()));
            if (!scope.organizations().isEmpty()) alternatives.add(root.get("orgUnitId").in(scope.organizations()));
            if (!scope.departments().isEmpty()) alternatives.add(root.get("departmentId").in(scope.departments()));
            return cb.and(tenant, cb.or(alternatives.toArray(Predicate[]::new)));
        };
    }

    private static Resolved resolve(UserAuthorizationSnapshot snapshot, String permission) {
        boolean legacy = false;
        UUID selfId = null;
        Set<UUID> organizations = new HashSet<>();
        Set<UUID> departments = new HashSet<>();
        for (var grant : snapshot.activeGrants(permission, UtcTime.now())) {
            switch (grant.scope()) {
                case LEGACY -> legacy = true;
                case SELF -> selfId = snapshot.membershipId();
                case ORGANIZATION, ORGANIZATION_TREE, SPECIFIED_ORGANIZATIONS -> organizations.addAll(grant.scopeIds());
                case DEPARTMENT, DEPARTMENT_TREE, SPECIFIED_DEPARTMENTS -> departments.addAll(grant.scopeIds());
                default -> { /* 工单关系不能提供用户管理范围。 */ }
            }
        }
        return new Resolved(snapshot.tenantId(), legacy, selfId, organizations, departments);
    }

    private record Resolved(UUID tenantId, boolean legacy, UUID selfId, Set<UUID> organizations, Set<UUID> departments) {
        boolean contains(UUID tenant, UUID membership, UUID organization, UUID department) {
            return tenantId.equals(tenant) && organization != null && (legacy
                    || selfId != null && selfId.equals(membership)
                    || organizations.contains(organization)
                    || department != null && departments.contains(department));
        }
    }
}
