package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.DataScope;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.Origin;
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
    private static final String CITY = "CITY_COMPANY_ADMINISTRATOR";
    private static final String COUNTY = "COUNTY_COMPANY_ADMINISTRATOR";
    private static final String INSTALLER = "INSTALLATION_WORKER";
    private static final String MAINTAINER = "MAINTENANCE_WORKER";
    private static final String NETWORK = "NETWORK_DEPARTMENT_ADMINISTRATOR";
    private static final String TIETONG = "CMCC_TIETONG_ADMINISTRATOR";
    private static final String RESIDENTIAL = "RESIDENTIAL_NETWORK_MAINTENANCE_ADMINISTRATOR";
    private static final Set<String> ACCOUNT = Set.of(USER_MANAGE_VIEW, USER_MANAGE_UPDATE_DETAILS,
            USER_MANAGE_CONTACT_UPDATE, USER_AUTHORIZATION_VIEW);
    private final AuthorizationProfileRepository profiles;
    private final AuthorizationProfileVersionRepository versions;
    private final AuthorizationProfilePermissionRuleRepository rules;
    private final PermissionRepository permissions;

    private final OrgUnitRepository organizations;
    private final DepartmentRepository departments;

    public record Target(OrgUnitType type, String departmentCode) {
        boolean accepts(Definition profile) {
            if (!profile.fixed()) return true;
            if (type == null) return false;
            return switch (profile.code()) {
                case CITY -> type == OrgUnitType.CITY;
                case COUNTY -> type == OrgUnitType.COUNTY;
                case NETWORK -> "NETWORK_DEPARTMENT".equals(departmentCode);
                case TIETONG -> "CMCC_TIETONG".equals(departmentCode);
                case RESIDENTIAL -> "RESIDENTIAL_NETWORK_MAINTENANCE".equals(departmentCode);
                case INSTALLER, MAINTAINER -> departmentCode != null;
                default -> false;
            };
        }
    }

    // 部门只决定哪些岗位可以手动分配，不产生任职或权限。
    Target target(User user) {
        var org = organizations.findByTenantIdAndId(user.getTenantId(), user.getOrgUnitId())
                .filter(o -> o.getStatus() == TenantStatus.ACTIVE);
        if (org.isEmpty()) return new Target(null, null);
        if (user.getDepartmentId() == null) return new Target(org.get().getUnitType(), null);
        return departments.findByTenantIdAndId(user.getTenantId(), user.getDepartmentId())
                .filter(d -> d.getStatus() == DepartmentStatus.ACTIVE && user.getOrgUnitId().equals(d.getOrgUnitId()))
                .map(d -> new Target(org.get().getUnitType(), d.getCode())).orElse(new Target(null, null));
    }

    public record Definition(UUID id, String code, String name, int version, List<String> permissions,
                             boolean fixed, String summary) {

        public boolean delegable() {
            return !fixed() && permissions.stream().allMatch(p -> p.startsWith("work-order:")
                    && !p.contains(":self-") && !p.endsWith(":cancel") && !p.endsWith(":audit:view"));
        }
        public List<String> actionScopes(String permission) {
            if (fixed() || !permissions.contains(permission) || reporterOnly(permissions)) return List.of();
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
            if (fixed() || permissions.stream().anyMatch(p -> p.contains(":verification:reporter-")))
                return List.of("DEFAULT");
            return List.of("DEFAULT", "DEPARTMENT", "DEPARTMENT_TREE", "ORGANIZATION",
                    "ORGANIZATION_TREE", "SPECIFIED_DEPARTMENTS", "SPECIFIED_ORGANIZATIONS");
        }
    }

    public List<Definition> available(UUID tenant) {
        List<Definition> result = new ArrayList<>(STANDARD);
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
                    version.getVersionNo(), list.stream().sorted().toList(), false, null));
        }
        return result;
    }

    private static boolean supported(String name) {
        return name != null && (ACCOUNT.contains(name) || DASHBOARD_STATISTICS_VIEW.equals(name)
                || (name.startsWith("work-order:") && !name.contains(":transfer:")));
    }

    // 管理岗位只组合已接入范围判定的动作。系统账号基线、逐项转授权和系统配置不随岗位发放。
    private static final List<Definition> STANDARD = List.of(
            standard(CITY, "市公司管理员", "本市及下属县公司 · 人员资料、授权查看、工单调度、跨组织移交、验收、审计和导出"),
            standard(COUNTY, "县公司管理员", "仅本县公司 · 人员资料、授权查看、工单调度、跨组织移交、验收、审计和导出"),
            standard(TIETONG, "铁通管理员", "本部门及下级人员 · 协作处理工单，按责任部门调度、验收和导出"),
            standard(RESIDENTIAL, "驻地网管理员", "本部门及下级人员 · 提单，按提单部门验收、审计和导出"),
            standard(INSTALLER, "装维人员", "处理箱门未关工单，提交并跟踪本人网络故障和破损箱体更换工单"),
            standard(MAINTAINER, "维护人员", "处理网络故障和破损箱体更换工单，提交并跟踪本人箱门未关工单"),
            standard(NETWORK, "移动网络部管理员", "本部门及下级人员资料 · 查看本县人员，调度和管控本组织工单")
    );

    private static Definition standard(String code, String name, String summary) {
        Set<String> keys = new HashSet<>();
        Set<String> names = new TreeSet<>();
        if (!INSTALLER.equals(code) && !MAINTAINER.equals(code)) {
            names.addAll(ACCOUNT);
            names.add(DASHBOARD_STATISTICS_VIEW);
            names.add(PermissionCatalog.DEPARTMENT_VIEW);
            keys.addAll(Set.of(ALL_AUDITORS, ALL_VERIFIERS, WORK_ORDER_EXPORTER));
        }
        switch (code) {
            case CITY, COUNTY -> {
                keys.add(ALL_DISPATCHERS);
                workOrderEntries().forEach(entry -> names.addAll(entry.transferCoordinatorPermissions()));
            }
            case NETWORK -> keys.addAll(Set.of(ALL_DISPATCHERS, ALL_CONTROLLERS));
            case TIETONG -> keys.addAll(Set.of(ALL_WORKERS, ALL_DISPATCHERS, "PROFILE_BOX_DOOR_OPEN_WORKER"));
            case RESIDENTIAL -> keys.add(ALL_REPORTERS);
            case INSTALLER -> keys.addAll(Set.of("PROFILE_BOX_DOOR_OPEN_WORKER", "PROFILE_NETWORK_FAULT_REPORTER",
                    "PROFILE_DAMAGED_BOX_REPLACEMENT_REPORTER"));
            case MAINTAINER -> keys.addAll(Set.of(ALL_WORKERS, "PROFILE_BOX_DOOR_OPEN_REPORTER"));
            default -> throw new IllegalArgumentException("未知岗位");
        }
        for (var template : templates(false)) {
            if (keys.remove(template.systemKey()))
                template.rules().forEach(rule -> names.add(rule.permissionName()));
        }
        if (!keys.isEmpty()) throw new IllegalStateException("岗位组件缺失 " + keys);
        return new Definition(UUID.nameUUIDFromBytes(("position/" + code).getBytes(StandardCharsets.UTF_8)),
                code, name, CITY.equals(code) || COUNTY.equals(code) ? 2 : 1, List.copyOf(names), true, summary);
    }

    static Origin origin(PositionAssignment row) {
        if (row.getParentId() != null) return Origin.OTHER;
        return STANDARD.stream().filter(p -> p.id().equals(row.getProfileId())).findFirst()
                .map(p -> switch (p.code()) {
                    case CITY, COUNTY -> Origin.COMPANY_ADMINISTRATOR;
                    case INSTALLER, MAINTAINER -> Origin.FIELD_WORKER;
                    default -> Origin.OTHER;
                }).orElse(Origin.OTHER);
    }

    String summary(PositionAssignment row) {
        return STANDARD.stream().filter(p -> p.id().equals(row.getProfileId()) && p.version() == row.getProfileVersion())
                .map(Definition::summary).findFirst().orElse(null);
    }

    boolean validForHolder(PositionAssignment row, User holder) {
        return STANDARD.stream().filter(p -> p.id().equals(row.getProfileId())).findFirst()
                .map(p -> target(holder).accepts(p)).orElse(true);
    }

    // 仅含提单动作的模板不因指定受托人所在部门而扩大工单读取范围。
    static boolean reporterOnly(Collection<String> permissions) {
        return permissions.stream().anyMatch(p -> p.contains(":verification:reporter-"))
                && permissions.stream().allMatch(p -> PermissionCatalog.workOrderEntries().stream()
                        .anyMatch(entry -> entry.frontlinePermissions().contains(p)));
    }

    public static DataScope scopeFor(Definition profile, String permission, String selection) {
        if (permission.endsWith(":report") || permission.endsWith(":withdraw")
                || permission.contains(":verification:reporter-")) return DataScope.REPORTER;
        if (permission.endsWith(":response:submit") || permission.endsWith(":hold") || permission.endsWith(":resume")
                || permission.endsWith(":assignment:accept") || permission.endsWith(":assignment:reject"))
            return DataScope.PARTICIPANT;
        if (!profile.fixed() && reporterOnly(profile.permissions())) return DataScope.REPORTER;
        if (!"DEFAULT".equals(selection)) return DataScope.valueOf(selection);
        if (profile.fixed()) {
            if (CITY.equals(profile.code())) return DataScope.ORGANIZATION_TREE;
            if (COUNTY.equals(profile.code())) return DataScope.ORGANIZATION;
            if (INSTALLER.equals(profile.code()) || MAINTAINER.equals(profile.code())) {
                // 同一岗位按工单类型区分提单人和处理人，不能把本人提单的查询扩大到协作范围。
                boolean boxDoor = permission.startsWith("work-order:box-door-open:");
                return boxDoor == INSTALLER.equals(profile.code()) ? DataScope.COLLABORATION : DataScope.REPORTER;
            }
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
