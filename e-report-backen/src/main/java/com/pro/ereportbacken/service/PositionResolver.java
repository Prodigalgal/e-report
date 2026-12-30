package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.DataScope;
import com.pro.ereportbacken.security.PermissionCatalog;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.EffectivePermissionGrant;
import com.pro.ereportbacken.time.UtcTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class PositionResolver {
    private final PositionAssignmentRepository assignments;
    private final PositionCatalog catalog;
    private final UserRepository users;
    private final DepartmentRepository departments;
    private final OrganizationHierarchyService hierarchy;
    private final PermissionGrantRepository grants;
    private final PermissionRepository permissions;
    private final PermissionGrantChainService chains;

    // 只缓存旧原子快照。上游撤销、调岗、部门停用均可立即影响任职，无须缓存全租户的派生依赖图。
    public UserAuthorizationSnapshot enrich(UserAuthorizationSnapshot base) {
        var rows = assignments.findByTenantIdAndMembershipIdAndRevokedAtIsNullOrderByValidFromDesc(
                base.tenantId(), base.membershipId());
        if (rows.isEmpty()) return base;
        var holder = users.findByTenantIdAndId(base.tenantId(), base.membershipId()).orElseThrow();
        var now = UtcTime.now();
        var all = new ArrayList<>(base.grants());
        for (var row : rows) {
            if (row.getKind() == PositionAssignment.Kind.DELEGATION || !valid(row, holder, now)) continue;
            all.addAll(resolve(row, holder));
        }
        // Filter before token restriction so a narrow token cannot shed the field role but retain old dispatch rights.
        if (!base.isBaselineAdministrator(now) && all.stream().anyMatch(
                grant -> grant.origin() == UserAuthorizationSnapshot.Origin.FIELD_WORKER && grant.activeAt(now))) {
            all.removeIf(grant -> grant.scope() == DataScope.LEGACY
                    && (grant.permissionName().endsWith(":assignment:create")
                    || grant.permissionName().endsWith(":assignment:reassign")));
        }
        return new UserAuthorizationSnapshot(base.membershipId(), base.tenantId(), base.orgUnitId(),
                base.authorizationVersion(), base.username(), base.systemKey(), base.status(), all);
    }

    public boolean valid(PositionAssignment row, User holder, LocalDateTime now) {
        UUID tenant = holder.getTenantId();
        if (!row.current(now) || !tenant.equals(row.getTenantId()) || holder.getStatus() != UserStatus.ACTIVE
                || !holder.getId().equals(row.getMembershipId()) || !row.getOrgUnitId().equals(holder.getOrgUnitId())
                || !Objects.equals(row.getDepartmentId(), holder.getDepartmentId())) return false;
        var issuer = users.findByTenantIdAndId(tenant, row.getIssuedBy()).orElse(null);
        if (issuer == null || issuer.getStatus() != UserStatus.ACTIVE
                || !hierarchy.treeContains(tenant, issuer.getOrgUnitId(), row.getOrgUnitId())) return false;
        if (row.getDepartmentId() != null && departments.findByTenantIdAndId(tenant, row.getDepartmentId())
                .filter(d -> d.getStatus() == DepartmentStatus.ACTIVE && d.getOrgUnitId().equals(row.getOrgUnitId()))
                .isEmpty()) return false;
        if (!catalog.validForHolder(row, holder)
                || !hierarchy.activeOrganization(tenant, issuer.getOrgUnitId())
                || !hierarchy.activeOrganization(tenant, holder.getOrgUnitId())) return false;
        if (row.getParentId() != null) {
            var parent = assignments.findByTenantIdAndId(tenant, row.getParentId()).orElse(null);
            return parent != null && parent.getKind() == PositionAssignment.Kind.DELEGATION
                    && parent.getParentId() == null && row.getProfileId().equals(parent.getProfileId())
                    && row.getProfileVersion() == parent.getProfileVersion()
                    && row.getDepartmentId() != null && row.getDepartmentId().equals(parent.getDepartmentId())
                    && row.getOrgUnitId().equals(parent.getOrgUnitId()) && valid(parent, issuer, now)
                    && coveredUntil(row.getExpiresAt(), parent.getExpiresAt())
                    && parent.getRules().size() == row.getRules().size()
                    && row.getRules().stream().allMatch(child -> parent.getRules().stream().anyMatch(p ->
                            p.getPermissionName().equals(child.getPermissionName())
                            && p.getSourceGrantId().equals(child.getSourceGrantId())
                            && p.getDataScope() == child.getDataScope()));
        }
        var sources = grants.findAllById(row.getRules().stream().map(PositionAssignment.Rule::getSourceGrantId).toList())
                .stream().collect(Collectors.toMap(PermissionGrant::getId, g -> g));
        var codes = permissions.findAllById(sources.values().stream().map(PermissionGrant::getPermissionId).toList())
                .stream().collect(Collectors.toMap(Permission::getId, Permission::getName));
        for (var rule : row.getRules()) {
            var grant = sources.get(rule.getSourceGrantId());
            if (grant == null || !tenant.equals(grant.getTenantId()) || !issuer.getId().equals(grant.getMembershipId())
                    || !Boolean.TRUE.equals(grant.getGrantOption()) || !PermissionCatalog.contains(rule.getPermissionName())
                    || !rule.getPermissionName().equals(codes.get(grant.getPermissionId()))
                    || !coveredUntil(row.getExpiresAt(), grant.getExpiresAt())
                    || !chains.isEffectivelyActive(grant, now)) return false;
        }
        return !row.getRules().isEmpty();
    }

    public static boolean coveredUntil(LocalDateTime requested, LocalDateTime ceiling) {
        return ceiling == null || requested != null && !requested.isAfter(ceiling);
    }

    public List<EffectivePermissionGrant> resolve(PositionAssignment row, User user) {
        if (!hierarchy.activeOrganization(user.getTenantId(), user.getOrgUnitId())) return List.of();
        var scopes = new EnumMap<DataScope, Set<UUID>>(DataScope.class);
        var result = new ArrayList<EffectivePermissionGrant>();
        var origin = PositionCatalog.origin(row);
        // 同样收紧升级前签发的提单员委派和下游任职，无须重写历史记录。
        boolean reporterOnly = PositionCatalog.reporterOnly(row.getRules().stream()
                .map(PositionAssignment.Rule::getPermissionName).toList());
        for (var rule : row.getRules()) {
            var scope = reporterOnly ? DataScope.REPORTER : rule.getDataScope();
            var ids = scopes.computeIfAbsent(scope, s -> resolveIds(s, user, row.selectedIds()));
            if (ids.isEmpty()) return List.of();
            result.add(new EffectivePermissionGrant(row.getId(), rule.getPermissionName(), false,
                    row.getValidFrom(), row.getExpiresAt(), scope, ids, origin));
        }
        return result;
    }

    private Set<UUID> resolveIds(DataScope scope, User user, Set<UUID> selected) {
        UUID tenant = user.getTenantId(), org = user.getOrgUnitId(), dept = user.getDepartmentId();
        return switch (scope) {
            case SELF, REPORTER, PARTICIPANT -> Set.of(user.getId());
            case ORGANIZATION -> Set.of(org);
            case ORGANIZATION_TREE -> hierarchy.activeDescendantIds(tenant, org);
            case SPECIFIED_ORGANIZATIONS -> hierarchy.activeDescendantIds(tenant, org).containsAll(selected)
                    ? selected : Set.of();
            case SPECIFIED_DEPARTMENTS -> {
                var permitted = hierarchy.activeDescendantIds(tenant, org);
                var rows = departments.findByTenantIdAndIdIn(tenant, selected);
                yield rows.size() == selected.size() && rows.stream().allMatch(d ->
                        permitted.contains(d.getOrgUnitId()) && d.getStatus() == DepartmentStatus.ACTIVE)
                        ? selected : Set.of();
            }
            case DEPARTMENT, DEPARTMENT_TREE, REPORTING_DEPARTMENT, RESPONSIBLE_DEPARTMENT, COLLABORATION -> {
                var d = dept == null ? null : departments.findByTenantIdAndId(tenant, dept).orElse(null);
                if (d == null || !org.equals(d.getOrgUnitId()) || d.getStatus() != DepartmentStatus.ACTIVE) yield Set.of();
                if (scope != DataScope.DEPARTMENT_TREE) yield Set.of(dept);
                yield departments.findByTenantIdAndOrgUnitIdAndPathStartingWithOrderByPathAsc(tenant, org, d.getPath())
                        .stream().filter(item -> item.getStatus() == DepartmentStatus.ACTIVE)
                        .map(Department::getId).collect(Collectors.toUnmodifiableSet());
            }
            case LEGACY -> Set.of();
        };
    }
}
