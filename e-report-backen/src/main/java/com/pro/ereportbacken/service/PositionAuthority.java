package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.*;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.EffectivePermissionGrant;
import com.pro.ereportbacken.time.UtcTime;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.pro.ereportbacken.security.PermissionCatalog.*;

@Service
@RequiredArgsConstructor
class PositionAuthority {
    private final UserRepository users;
    private final TenantContext tenants;
    private final UserAuthorizationCache cache;
    private final AdministrativeControlService control;
    private final PositionAssignmentRepository assignments;
    private final PositionResolver resolver;

    record Context(User actor, User target, UserAuthorizationSnapshot snapshot,
                   Map<String, EffectivePermissionGrant> issuable, List<PositionAssignment> delegations) {
        boolean has(String action) {
            return AccountScopePolicy.covers(snapshot, action, target);
        }

        boolean direct(PositionCatalog.Definition profile) {
            return has(USER_AUTHORIZATION_GRANT) && has(AUTHORIZATION_TEMPLATE_APPLY)
                    && issuable.keySet().containsAll(profile.permissions());
        }

        boolean mayDelegate(PositionCatalog.Definition profile) {
            return target.getDepartmentId() != null && profile.delegable() && direct(profile)
                    && has(USER_AUTHORIZATION_GRANT_OPTION_ISSUE);
        }

        PositionAssignment delegation(PositionCatalog.Definition profile) {
            return delegations.stream().filter(d -> profile.id().equals(d.getProfileId())
                    && profile.version() == d.getProfileVersion()).findFirst().orElse(null);
        }

        boolean mayRevoke(PositionAssignment row) {
            if (actor.getId().equals(target.getId())) return false;
            if (row.getParentId() != null && delegations.stream()
                    .anyMatch(parent -> parent.getId().equals(row.getParentId()))) return true;
            return has(USER_AUTHORIZATION_REVOKE) && row.getRules().stream()
                    .allMatch(r -> issuable.containsKey(r.getPermissionName()))
                    && (row.getKind() != PositionAssignment.Kind.DELEGATION || has(USER_AUTHORIZATION_GRANT_OPTION_ISSUE));
        }
    }

    Context authorize(UUID id, boolean write, boolean lock) {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || !(auth.getPrincipal() instanceof TenantUserDetails principal)
                || !tenants.requireTenantId().equals(principal.tenantId())
                || !principal.authorizationSnapshot().authorities().contains(USER_AUTHORIZATION_VIEW)) {
            throw new AccessDeniedException("无权查看岗位");
        }
        var tenant = principal.tenantId();
        var actorId = principal.membershipId();
        if (lock) {
            // 按稳定顺序锁定任命人和目标，串行化并发任命、撤销和受托人分配操作。
            for (var member : new TreeSet<>(List.of(actorId, id)))
                users.findByTenantIdAndIdForAuthorizationUpdate(tenant, member).orElseThrow(PositionAuthority::denied);
        }
        var actor = users.findByTenantIdAndId(tenant, actorId).orElseThrow(PositionAuthority::denied);
        var target = users.findByTenantIdAndId(tenant, id).orElseThrow(PositionAuthority::denied);
        control.require(target, write ? AdministrativeControlAction.MANAGE_ACCESS : AdministrativeControlAction.VIEW_AUTHORIZATION);
        var snapshot = cache.snapshot(actor).restrictedTo(principal.authorizationSnapshot().authorities());
        if (!actor.getOrgUnitId().equals(principal.orgUnitId())
                || !AccountScopePolicy.covers(snapshot, USER_AUTHORIZATION_VIEW, target)
                || !AccountScopePolicy.covers(snapshot, USER_MANAGE_VIEW, target)) throw denied();
        LocalDateTime now = UtcTime.now();
        var issuable = snapshot.activeGrants(now).stream().filter(EffectivePermissionGrant::grantOption)
                .collect(Collectors.toMap(EffectivePermissionGrant::permissionName, g -> g, (a, b) -> a));
        var delegated = new ArrayList<PositionAssignment>();
        if (actor.getDepartmentId() != null && actor.getDepartmentId().equals(target.getDepartmentId())
                && actor.getOrgUnitId().equals(target.getOrgUnitId())) {
            for (var row : assignments.findByTenantIdAndMembershipIdAndRevokedAtIsNullOrderByValidFromDesc(tenant, actorId))
                if (row.getKind() == PositionAssignment.Kind.DELEGATION && resolver.valid(row, actor, now))
                    delegated.add(row);
        }
        return new Context(actor, target, snapshot, issuable, delegated);
    }

    static AccessDeniedException denied() {
        return new AccessDeniedException("岗位、人员或授权范围不允许此操作");
    }
}
