package com.pro.ereportbacken.service;

import com.pro.ereportbacken.model.dto.PositionDTO.Diagnosis;
import com.pro.ereportbacken.model.pojo.*;
import com.pro.ereportbacken.repository.*;
import com.pro.ereportbacken.security.*;
import com.pro.ereportbacken.time.UtcTime;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

import static com.pro.ereportbacken.security.PermissionCatalog.*;
import static com.pro.ereportbacken.service.PositionAuthority.denied;

@Service
@RequiredArgsConstructor
public class PositionDiagnosisService {
    private final PositionAuthority authority;
    private final WorkOrderRepository orders;
    private final UserRepository users;
    private final WorkOrderAccessPolicy workOrders;
    private final OrganizationHierarchyService tree;
    private final UserAuthorizationCache cache;
    private final AdministrativeControlService control;

    @Transactional(readOnly = true)
    public Diagnosis diagnose(UUID id, String permission, UUID orderId, UUID memberId) {
        var ctx = authority.authorize(id, false, false);
        var subject = ctx.target();
        if (subject.getStatus() != UserStatus.ACTIVE) return new Diagnosis(false, List.of("账号当前不可用"));
        var snapshot = cache.snapshot(subject);
        if (!PermissionCatalog.contains(permission) || (orderId == null) == (memberId == null))
            throw new IllegalArgumentException("请选择有效权限和一个诊断对象");
        var reasons = new ArrayList<String>();
        var grants = snapshot.activeGrants(permission, UtcTime.now());
        if (grants.isEmpty()) return new Diagnosis(false, List.of("未持有该动作的有效授权"));
        boolean allowed;
        if (orderId != null) {
            if (!permission.startsWith("work-order:")) throw new IllegalArgumentException("请选择工单权限");
            var order = orders.findByTenantIdAndId(subject.getTenantId(), orderId).orElseThrow(PositionAuthority::denied);
            workOrders.requireReadAccess(order);
            allowed = workOrders.diagnose(snapshot, subject, order, permission);
            reasons.add("仅判断动作权限与工单关系，执行时另行检查状态、版本和回单自验限制");
        } else {
            if (!permission.startsWith("user:manage:") && !permission.startsWith("user:authorization:"))
                throw new IllegalArgumentException("此动作不支持人员范围诊断");
            var member = users.findByTenantIdAndId(subject.getTenantId(), memberId).orElseThrow(PositionAuthority::denied);
            control.require(member, AdministrativeControlAction.VIEW_PROFILE);
            if (!AccountScopePolicy.covers(ctx.snapshot(), USER_MANAGE_VIEW, member)) throw denied();
            allowed = tree.treeContains(subject.getTenantId(), subject.getOrgUnitId(), member.getOrgUnitId())
                    && AccountScopePolicy.covers(snapshot, permission, member)
                    && (member.getSystemKey() != UserSystemKey.SUPER_ADMINISTRATOR
                    || subject.getSystemKey() == UserSystemKey.SUPER_ADMINISTRATOR);
            if (id.equals(memberId) && !Set.of(USER_MANAGE_VIEW, USER_AUTHORIZATION_VIEW, USER_MANAGE_UPDATE_DETAILS,
                    USER_MANAGE_CONTACT_UPDATE).contains(permission)) allowed = false;
            reasons.add("仅诊断人员范围，授权写入还需校验具体授权来源及有效期");
        }
        reasons.add(allowed ? "有效授权覆盖所选对象" : "组织、部门或参与关系未覆盖所选对象，或命中账号保护规则");
        reasons.add("有效来源共 " + grants.size() + " 条");
        return new Diagnosis(allowed, reasons);
    }
}
