package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.DataScope;
import com.pro.ereportbacken.security.PermissionCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;

import static com.pro.ereportbacken.security.BuiltInAuthorizationProfileCatalog.*;
import static com.pro.ereportbacken.security.PermissionCatalog.*;

/** 只开放已接入资源范围判定的动作。部门负责人定义不进入可平铺的模板目录。 */
@Service
@RequiredArgsConstructor
public class PositionCatalog {
    private static final String NETWORK = "NETWORK_DEPARTMENT_ADMINISTRATOR";
    private static final String TIETONG = "CMCC_TIETONG_ADMINISTRATOR";
    private static final String RESIDENTIAL = "RESIDENTIAL_NETWORK_MAINTENANCE_ADMINISTRATOR";
    private static final Set<String> ACCOUNT = Set.of(USER_MANAGE_VIEW, USER_MANAGE_UPDATE_DETAILS,
            USER_MANAGE_CONTACT_UPDATE, USER_AUTHORIZATION_VIEW);
    private final AuthorizationProfileRepository profiles;
    private final AuthorizationProfileVersionRepository versions;
    private final AuthorizationProfilePermissionRuleRepository rules;
    private final PermissionRepository permissions;

    public record Definition(UUID id, String code, String name, int version, List<String> permissions, boolean manager) {
        public boolean delegable() {
            return !manager && permissions.stream().allMatch(p -> p.startsWith("work-order:")
                    && !p.contains(":self-") && !p.endsWith(":cancel") && !p.endsWith(":audit:view"));
        }
        public List<String> actionScopes(String permission) {
            if (manager || !permissions.contains(permission)) return List.of();
            var base = scopeFor(this, permission, "DEFAULT");
            if (permission.endsWith(":report") || permission.endsWith(":withdraw")
                    || permission.contains(":verification:reporter-") || base == DataScope.PARTICIPANT)
                return List.of();
            if (ACCOUNT.contains(permission))
                return List.of("SELF", "DEPARTMENT", "DEPARTMENT_TREE", "ORGANIZATION", "ORGANIZATION_TREE");
            if (permission.endsWith(":claim")) return List.of("COLLABORATION", "RESPONSIBLE_DEPARTMENT");
            var choices = new ArrayList<>(List.of("DEPARTMENT", "DEPARTMENT_TREE", "ORGANIZATION", "ORGANIZATION_TREE",
                    "REPORTING_DEPARTMENT", "RESPONSIBLE_DEPARTMENT"));
            if (permission.contains(":verification:") || permission.endsWith(":view") || permission.endsWith(":export")
                    || permission.endsWith(":attachment:read")) choices.add("REPORTER");
            if (permission.endsWith(":view") || permission.endsWith(":export") || permission.endsWith(":attachment:read"))
                choices.addAll(List.of("PARTICIPANT", "COLLABORATION"));
            return choices;
        }
        public List<String> scopes() {
            if (manager || permissions.stream().anyMatch(p -> p.contains(":verification:reporter-")))
                return List.of("DEFAULT");
            return List.of("DEFAULT", "DEPARTMENT", "DEPARTMENT_TREE", "ORGANIZATION",
                    "ORGANIZATION_TREE", "SPECIFIED_DEPARTMENTS", "SPECIFIED_ORGANIZATIONS");
        }
    }

    public List<Definition> available(UUID tenant) {
        List<Definition> result = new ArrayList<>();
        result.add(manager(NETWORK, "移动网络部管理员"));
        result.add(manager(TIETONG, "铁通管理员"));
        result.add(manager(RESIDENTIAL, "驻地网维护管理员"));
        List<AuthorizationProfile> active = profiles.findByTenantIdAndActiveTrueOrderBySortOrderAscDisplayNameAsc(tenant)
                .stream().filter(p -> p.getCurrentVersionId() != null).toList();
        List<UUID> ids = active.stream().map(AuthorizationProfile::getCurrentVersionId).toList();
        if (ids.isEmpty()) return result;
        var published = versions.findAllById(ids).stream()
                .filter(v -> tenant.equals(v.getTenantId()) && v.getStatus() == AuthorizationProfileVersionStatus.PUBLISHED)
                .collect(Collectors.toMap(AuthorizationProfileVersion::getId, v -> v));
        var byVersion = rules.findByTenantIdAndProfileVersionIdInOrderBySortOrderAsc(tenant, ids).stream()
                .collect(Collectors.groupingBy(AuthorizationProfilePermissionRule::getProfileVersionId));
        var names = permissions.findByNameIn(PermissionCatalog.names()).stream()
                .collect(Collectors.toMap(Permission::getId, Permission::getName));
        for (var profile : active) {
            var version = published.get(profile.getCurrentVersionId());
            if (version == null || !version.getProfileId().equals(profile.getId())) continue;
            var list = byVersion.getOrDefault(version.getId(), List.of()).stream()
                    .map(r -> names.get(r.getPermissionId())).toList();
            if (list.isEmpty() || !list.stream().allMatch(PositionCatalog::supported)) continue;
            result.add(new Definition(profile.getId(), profile.getCode(), profile.getDisplayName(),
                    version.getVersionNo(), list.stream().sorted().toList(), false));
        }
        return result;
    }

    private static boolean supported(String name) {
        return name != null && (ACCOUNT.contains(name) || DASHBOARD_STATISTICS_VIEW.equals(name)
                || (name.startsWith("work-order:") && !name.contains(":transfer:")));
    }

    private Definition manager(String code, String name) {
        Set<String> keys = new HashSet<>(Set.of(ALL_AUDITORS, ALL_VERIFIERS, WORK_ORDER_EXPORTER));
        switch (code) {
            case NETWORK -> keys.addAll(Set.of(ALL_DISPATCHERS, ALL_CONTROLLERS));
            case TIETONG -> keys.addAll(Set.of(ALL_WORKERS, ALL_DISPATCHERS, "PROFILE_BOX_DOOR_OPEN_WORKER"));
            case RESIDENTIAL -> keys.add(ALL_REPORTERS);
            default -> throw new IllegalArgumentException("未知部门岗位");
        }
        Set<String> names = new TreeSet<>(ACCOUNT);
        names.add(DASHBOARD_STATISTICS_VIEW);
        names.add(PermissionCatalog.DEPARTMENT_VIEW);
        templates(false).stream().filter(t -> keys.contains(t.systemKey()))
                .forEach(t -> t.rules().forEach(r -> names.add(r.permissionName())));
        return new Definition(UUID.nameUUIDFromBytes(("position/" + code).getBytes(StandardCharsets.UTF_8)),
                code, name, 1, List.copyOf(names), true);
    }

    public static DataScope scopeFor(Definition profile, String permission, String selection) {
        if (permission.endsWith(":report") || permission.endsWith(":withdraw")
                || permission.contains(":verification:reporter-")) return DataScope.REPORTER;
        if (permission.endsWith(":response:submit") || permission.endsWith(":hold") || permission.endsWith(":resume")
                || permission.endsWith(":assignment:accept") || permission.endsWith(":assignment:reject"))
            return DataScope.PARTICIPANT;
        if (!"DEFAULT".equals(selection)) return DataScope.valueOf(selection);
        if (profile.manager()) {
            if (ACCOUNT.contains(permission))
                return NETWORK.equals(profile.code()) && USER_MANAGE_VIEW.equals(permission)
                        ? DataScope.ORGANIZATION : DataScope.DEPARTMENT_TREE;
            if (PermissionCatalog.DEPARTMENT_VIEW.equals(permission)) return DataScope.ORGANIZATION;
            if (NETWORK.equals(profile.code())) return DataScope.ORGANIZATION;
            if (RESIDENTIAL.equals(profile.code())) return DataScope.REPORTING_DEPARTMENT;
            if (permission.endsWith(":claim") || permission.endsWith(":view") && !permission.endsWith(":audit:view")
                    || permission.endsWith(":attachment:read")) return DataScope.COLLABORATION;
            return DataScope.RESPONSIBLE_DEPARTMENT;
        }
        if (ACCOUNT.contains(permission)) return DataScope.ORGANIZATION;
        if (profile.permissions().stream().anyMatch(p -> p.contains(":verification:reporter-")))
            return DataScope.REPORTER;
        if (permission.endsWith(":claim")) return DataScope.COLLABORATION;
        if (profile.permissions().stream().anyMatch(p -> p.endsWith(":claim"))) return DataScope.COLLABORATION;
        return DataScope.ORGANIZATION;
    }
}
