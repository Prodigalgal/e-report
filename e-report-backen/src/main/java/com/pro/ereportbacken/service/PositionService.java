package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.dto.PositionDTO.*;
import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.model.pojo.PositionAssignment.Kind;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.*;
import com.pro.ereportbacken.security.UserAuthorizationSnapshot.EffectivePermissionGrant;
import com.pro.ereportbacken.service.PositionAuthority.Context;
import com.pro.ereportbacken.service.PositionCatalog.Definition;
import com.pro.ereportbacken.time.UtcTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static com.pro.ereportbacken.security.PermissionCatalog.*;
import static com.pro.ereportbacken.service.PositionAuthority.denied;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PositionService {
    private final PositionAuthority authority;
    private final PositionCatalog catalog;
    private final PositionResolver resolver;
    private final PositionAssignmentRepository assignments;
    private final AuthorizationVersionInvalidationService versions;
    private final UserAuthorizationCache cache;
    private final SecurityHashingService hashing;

    public View view(UUID id) {
        return describe(authority.authorize(id, false, false));
    }

    private View describe(Context ctx) {
        User target = ctx.target();
        var now = UtcTime.now();
        var profiles = catalog.available(target.getTenantId());
        List<Option> options = new ArrayList<>();
        boolean editable = !target.getId().equals(ctx.actor().getId()) && target.getStatus() == UserStatus.ACTIVE;
        var targetScope = catalog.target(target);
        for (var p : profiles) {
            if (!editable || !targetScope.accepts(p)) continue;
            boolean direct = ctx.direct(p);
            var delegation = ctx.delegation(p);
            if (!direct && delegation == null) continue;
            options.add(new Option(p.id(), p.name(), p.version(), direct ? p.scopes() : List.of("DEPARTMENT"),
                    true, ctx.mayDelegate(p), p.permissions(),
                    direct ? p.permissions().stream().filter(name -> !p.actionScopes(name).isEmpty())
                            .map(name -> new ActionRange(name, PermissionCatalog.require(name).displayName(),
                                    p.actionScopes(name))).toList() : List.of(), p.summary()));
        }
        List<Assignment> rows = new ArrayList<>();
        List<Source> sources = new ArrayList<>();
        Set<String> atomic = new HashSet<>();
        if (target.getStatus() == UserStatus.ACTIVE) {
            for (var grant : cache.snapshot(target).activeGrants(now)) {
                if (grant.scope() != DataScope.LEGACY) continue;
                atomic.add(grant.permissionName());
                sources.add(source(grant, "原子授权", true));
            }
        }
        for (var row : current(target)) {
            boolean active = resolver.valid(row, target, now);
            var resolved = resolver.resolve(row, target);
            active &= !resolved.isEmpty();
            boolean revoke = ctx.mayRevoke(row);
            boolean upgrade = active && revoke && row.getKind() != Kind.DELEGATION && row.getParentId() == null
                    && ctx.has(USER_AUTHORIZATION_ADJUST) && profiles.stream().anyMatch(p ->
                    p.id().equals(row.getProfileId()) && p.version() > row.getProfileVersion() && targetScope.accepts(p) && ctx.direct(p));
            rows.add(new Assignment(row.getId(), row.getProfileId(), row.getDisplayName(), row.getProfileVersion(),
                    row.getKind(), row.getScope(), row.selectedIds(), row.getValidFrom(), row.getExpiresAt(),
                    active, revoke, upgrade, catalog.summary(row)));
            if (row.getKind() != Kind.DELEGATION) {
                for (var grant : resolved) sources.add(source(grant, row.getDisplayName() + " V" + row.getProfileVersion(), active));
            }
        }
        var suggestions = profiles.stream().filter(p -> !p.fixed() && p.permissions().size() >= 3
                && atomic.containsAll(p.permissions()) && options.stream().anyMatch(o -> o.profileId().equals(p.id())))
                .sorted(Comparator.comparingInt((Definition p) -> p.permissions().size()).reversed()).limit(3)
                .map(p -> "现有原子权限覆盖「" + p.name() + "」，仅供核对，未自动任命").toList();
        return new View(rows, options, sources, suggestions, !options.isEmpty(), options.stream().anyMatch(Option::canDelegate));
    }

    public Preview preview(UUID id, Command command) {
        var plan = plan(authority.authorize(id, true, false), command);
        return new Preview(token(plan, minute()), plan.impacts(), plan.sources());
    }

    @Transactional
    public View apply(UUID id, Command command) {
        var ctx = authority.authorize(id, true, true);
        var plan = plan(ctx, command);
        long now = minute();
        boolean matches = false;
        if (command.previewToken() != null) {
            for (int age = 0; age < 5; age++)
                matches |= hashing.constantTimeEquals(token(plan, now - age), command.previewToken());
        }
        if (!matches) throw new IllegalArgumentException("预览已过期或人员、岗位及授权发生变化，请重新预览");
        var affected = new HashSet<UUID>();
        affected.add(id);
        if (plan.old() != null) {
            revoke(plan.old(), ctx.actor(), command.reason());
            for (var child : plan.children()) {
                revoke(child, ctx.actor(), "上级委派撤销");
                affected.add(child.getMembershipId());
            }
        }
        if (plan.next() != null) assignments.saveAndFlush(plan.next());
        versions.markChanged(ctx.target().getTenantId(), affected);
        return describe(ctx);
    }

    record MoveImpact(List<PositionAssignment> held, List<PositionAssignment> downstream) {
        int delegationCount() {
            return (int) held.stream().filter(row -> row.getKind() == Kind.DELEGATION).count();
        }
    }

    MoveImpact previewMove(User user, boolean revokeAll) {
        var now = UtcTime.now();
        // 同时覆盖已因调动暂停的记录，防止返回原组织时恢复被要求撤销的权限。
        var held = current(user).stream().filter(row -> row.getExpiresAt() == null
                || row.getExpiresAt().isAfter(now)).toList();
        if (held.isEmpty()) return new MoveImpact(List.of(), List.of());
        var ctx = authority.authorize(user.getId(), revokeAll, false);
        if (revokeAll && !held.stream().allMatch(ctx::mayRevoke)) throw denied();
        var children = held.stream().filter(row -> row.getKind() == Kind.DELEGATION)
                .flatMap(row -> assignments.findByTenantIdAndParentIdAndRevokedAtIsNull(
                        user.getTenantId(), row.getId()).stream())
                .filter(row -> row.getExpiresAt() == null || row.getExpiresAt().isAfter(now)).toList();
        return new MoveImpact(held, children);
    }

    // 仅由组织调动事务调用。目标用户已锁定，任职和直授权任意一步失败都回滚。
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    void revokeForMove(User user, MoveImpact impact) {
        if (impact.held().isEmpty()) return;
        var ctx = authority.authorize(user.getId(), true, false);
        if (!impact.held().stream().allMatch(ctx::mayRevoke)) throw denied();
        for (var row : impact.held()) revoke(row, ctx.actor(), "组织调动撤销全部可撤销授权");
        for (var child : impact.downstream()) revoke(child, ctx.actor(), "组织调动撤销上级委派");
        // 调动本身递增目标授权版本，下游人员需独立刷新。
        versions.markChanged(user.getTenantId(), impact.downstream().stream()
                .map(PositionAssignment::getMembershipId).distinct().toList());
    }

    private void revoke(PositionAssignment row, User actor, String reason) {
        row.setRevokedAt(UtcTime.now());
        row.setRevokedBy(actor.getId());
        row.setRevokeReason(reason);
        assignments.save(row);
    }

    private List<PositionAssignment> current(User target) {
        return assignments.findByTenantIdAndMembershipIdAndRevokedAtIsNullOrderByValidFromDesc(
                target.getTenantId(), target.getId());
    }

    private record Plan(PositionAssignment old, PositionAssignment next, List<PositionAssignment> children,
                        List<String> impacts, List<Source> sources, String payload) {}

    private static long minute() {
        return UtcTime.now().toEpochSecond(ZoneOffset.UTC) / 60;
    }

    private String token(Plan plan, long minute) {
        return hashing.protectedHash("position-preview-v1", minute + "|" + plan.payload());
    }

    private Plan plan(Context ctx, Command cmd) {
        var target = ctx.target();
        var tenant = target.getTenantId();
        var now = UtcTime.now();
        var existing = current(target);
        PositionAssignment old = null, next = null;
        List<PositionAssignment> children = List.of();
        List<String> impacts = new ArrayList<>();
        List<Source> sources = new ArrayList<>();
        if (cmd.action() == Action.REVOKE || cmd.action() == Action.UPGRADE) {
            old = existing.stream().filter(r -> r.getId().equals(cmd.assignmentId())).findFirst()
                    .orElseThrow(PositionAuthority::denied);
            if (!ctx.mayRevoke(old)) throw denied();
            children = assignments.findByTenantIdAndParentIdAndRevokedAtIsNull(tenant, old.getId());
            impacts.add("撤销「" + old.getDisplayName() + "」V" + old.getProfileVersion()
                    + "，其他独立来源继续有效");
            if (!children.isEmpty()) impacts.add("同时撤销该委派签发的 " + children.size() + " 条下游任职");
            for (var grant : resolver.resolve(old, target))
                sources.add(source(grant, "移除 · " + old.getDisplayName(), false));
        }
        if (cmd.action() != Action.REVOKE) {
            if (target.getStatus() != UserStatus.ACTIVE) throw denied();
            UUID profileId = old == null ? cmd.profileId() : old.getProfileId();
            var profile = catalog.available(tenant).stream().filter(p -> p.id().equals(profileId))
                    .findFirst().orElseThrow(PositionAuthority::denied);
            if (!Objects.equals(cmd.expectedVersion(), profile.version()))
                throw new IllegalArgumentException("岗位版本已更新，请重新选择");
            if (old != null && (!ctx.has(USER_AUTHORIZATION_ADJUST) || !ctx.direct(profile)
                    || old.getKind() == Kind.DELEGATION || old.getParentId() != null || !resolver.valid(old, target, now)
                    || profile.version() <= old.getProfileVersion())) throw denied();
            next = prepare(ctx, cmd, profile, old, now);
            for (var row : existing) {
                if (row == old || !row.current(now)) continue;
                if (row.getProfileId().equals(profile.id()) && (row.getKind() == Kind.DELEGATION) ==
                        (next.getKind() == Kind.DELEGATION))
                    throw new IllegalArgumentException("已存在该岗位或委派，请先核对原有记录");
            }
            var grants = resolver.resolve(next, target);
            if (grants.isEmpty()) throw new IllegalArgumentException("所选范围无效，请核对组织、部门及其启用状态");
            String verb = next.getKind() == Kind.DELEGATION ? "委派分配权，不授予本人业务操作权" : "授予岗位";
            impacts.add(verb + "「" + profile.name() + "」V" + profile.version() + "，涉及 " + grants.size() + " 项权限");
            if (old != null) impacts.add("同岗位现存 " + assignments.countByTenantIdAndProfileIdAndRevokedAtIsNull(
                    tenant, profile.id()) + " 条未撤销记录，本次仅升级选定人员");
            for (var grant : grants) sources.add(source(grant, verb, true));
        }
        var payload = new StringBuilder().append(ctx.actor().getId()).append('|').append(tenant).append('|')
                .append(target.getId()).append('|').append(target.getAuthorizationVersion()).append('|')
                .append(ctx.actor().getAuthorizationVersion()).append('|').append(target.getOrgUnitId()).append('|')
                .append(target.getDepartmentId()).append('|').append(cmd.action()).append('|').append(cmd.assignmentId())
                .append('|').append(hashing.sha256(cmd.reason())).append('|')
                .append(children.stream().map(PositionAssignment::getId).sorted().toList());
        if (next != null) {
            payload.append('|').append(next.getProfileId()).append('|').append(next.getProfileVersion())
                    .append('|').append(next.getKind()).append('|').append(next.getScope()).append('|')
                    .append(next.getScopeSelection()).append('|').append(next.getExpiresAt()).append('|').append(next.getParentId());
            next.getRules().forEach(rule -> payload.append('|').append(rule.getSourceGrantId()));
        }
        for (var source : sources)
            payload.append('|').append(source.permissionName()).append('|').append(source.scope())
                    .append('|').append(new TreeSet<>(source.scopeIds()));
        return new Plan(old, next, children, impacts, sources, payload.toString());
    }

    private PositionAssignment prepare(Context ctx, Command cmd, Definition profile, PositionAssignment old,
                                       LocalDateTime now) {
        User target = ctx.target();
        var row = new PositionAssignment();
        row.setTenantId(target.getTenantId());
        row.setMembershipId(target.getId());
        row.setOrgUnitId(target.getOrgUnitId());
        row.setDepartmentId(target.getDepartmentId());
        row.setProfileId(profile.id());
        row.setProfileCode(profile.code());
        row.setProfileVersion(profile.version());
        row.setDisplayName(profile.name());
        // 兼容 081 表和旧客户端。普通岗位同级，期限仅由 expiresAt 决定。
        boolean delegate = cmd.action() == Action.DELEGATE;
        if (cmd.kind() != null && delegate != (cmd.kind() == Kind.DELEGATION)) throw denied();
        row.setKind(delegate ? Kind.DELEGATION : Kind.SECONDARY);
        row.setIssuedBy(ctx.actor().getId());
        row.setValidFrom(now);
        row.setExpiresAt(old == null ? cmd.expiresAt() : old.getExpiresAt());
        row.setReason(cmd.reason().trim());
        if (!catalog.target(target).accepts(profile)) throw denied();
        if (row.getExpiresAt() == null && cmd.kind() == Kind.TEMPORARY
                || row.getExpiresAt() != null && !row.getExpiresAt().isAfter(now))
            throw new IllegalArgumentException("临时岗位需要有效截止时间，且授权不能已过期");
        String scope = old == null ? cmd.scope() : old.getScope();
        var ids = old == null ? cmd.scopeIds() : old.selectedIds();
        boolean specified = "SPECIFIED_DEPARTMENTS".equals(scope) || "SPECIFIED_ORGANIZATIONS".equals(scope);
        if (scope == null || specified == ids.isEmpty()) throw new IllegalArgumentException("请核对岗位范围与指定对象");
        row.setScope(scope);
        row.setScopeSelection(ids.stream().sorted().map(UUID::toString).collect(Collectors.joining(",")));
        if (!cmd.actionScopes().isEmpty() && (delegate || !ctx.direct(profile) || old != null
                || !cmd.actionScopes().entrySet().stream().allMatch(e ->
                        profile.actionScopes(e.getKey()).contains(e.getValue())))) throw denied();
        if (!ctx.direct(profile)) {
            var parent = ctx.delegation(profile);
            if (delegate || parent == null || !"DEPARTMENT".equals(scope)
                    || !PositionResolver.coveredUntil(row.getExpiresAt(), parent.getExpiresAt())) throw denied();
            row.setParentId(parent.getId());
            parent.getRules().forEach(r -> row.getRules().add(new PositionAssignment.Rule(
                    r.getPermissionName(), r.getDataScope(), r.getSourceGrantId())));
        } else {
            if (delegate ? !ctx.mayDelegate(profile) || !"DEPARTMENT".equals(scope)
                    : !profile.scopes().contains(scope)) throw denied();
            for (String permission : profile.permissions()) {
                var source = ctx.issuable().get(permission);
                if (!PositionResolver.coveredUntil(row.getExpiresAt(), source.expiresAt()))
                    throw new IllegalArgumentException("有效期超过上游授权：" + permission);
                var ruleScope = PositionCatalog.scopeFor(profile, permission,
                        cmd.actionScopes().getOrDefault(permission, scope));
                // 升级时延续已有动作范围，仅对新增动作使用岗位默认配置。
                if (old != null) ruleScope = old.getRules().stream().filter(r -> permission.equals(r.getPermissionName()))
                        .map(PositionAssignment.Rule::getDataScope).findFirst().orElse(ruleScope);
                row.getRules().add(new PositionAssignment.Rule(permission, ruleScope, source.grantId()));
            }
        }
        return row;
    }

    private Source source(EffectivePermissionGrant grant, String label, boolean active) {
        return new Source(grant.permissionName(), PermissionCatalog.require(grant.permissionName()).displayName(),
                label, grant.scope().name(), grant.scopeIds(), grant.expiresAt(), active);
    }
}
