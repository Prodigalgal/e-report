package com.pro.ereportbacken.model.pojo;

import com.pro.ereportbacken.security.DataScope;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;
import java.util.*;

@Entity
@Table(name = "position_assignments")
@Getter @Setter
public class PositionAssignment extends UuidV7Entity {
    public enum Kind { PRIMARY, SECONDARY, TEMPORARY, DELEGATION }
    private UUID tenantId;
    private UUID membershipId;
    private UUID orgUnitId;
    private UUID departmentId;
    private UUID profileId;
    private String profileCode;
    private String displayName;
    private int profileVersion;
    @Enumerated(EnumType.STRING)
    private Kind kind;
    private String scope;
    @Column(length = 4000)
    private String scopeSelection;
    private UUID issuedBy;
    private UUID parentId;
    private LocalDateTime validFrom;
    private LocalDateTime expiresAt;
    private String reason;
    private LocalDateTime revokedAt;
    private UUID revokedBy;
    private String revokeReason;

    // 每次任命固定当时的岗位版本、权限范围和上游授权，后续编辑模板不影响旧任职。
    @ElementCollection
    @CollectionTable(name = "position_rules", joinColumns = @JoinColumn(name = "assignment_id"))
    @OrderBy("permissionName ASC")
    private List<Rule> rules = new ArrayList<>();

    @Embeddable
    @Getter
    public static class Rule {
        private String permissionName;
        @Enumerated(EnumType.STRING)
        private DataScope dataScope;
        private UUID sourceGrantId;

        protected Rule() {}
        public Rule(String name, DataScope scope, UUID source) {
            permissionName = name;
            dataScope = scope;
            sourceGrantId = source;
        }
    }

    public Set<UUID> selectedIds() {
        if (scopeSelection == null || scopeSelection.isBlank()) return Set.of();
        return Arrays.stream(scopeSelection.split(",")).map(UUID::fromString)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public boolean current(LocalDateTime now) {
        return revokedAt == null && !validFrom.isAfter(now) && (expiresAt == null || expiresAt.isAfter(now));
    }
}
