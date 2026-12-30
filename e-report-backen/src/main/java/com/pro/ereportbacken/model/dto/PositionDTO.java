package com.pro.ereportbacken.model.dto;

import com.pro.ereportbacken.model.pojo.PositionAssignment.Kind;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDateTime;
import java.util.*;

public final class PositionDTO {
    private PositionDTO() {}
    public enum Action { ASSIGN, UPGRADE, REVOKE, DELEGATE }

    public record Command(@NotNull Action action, UUID assignmentId, UUID profileId, Kind kind,
                          String scope, @Size(max = 100) Set<UUID> scopeIds, LocalDateTime expiresAt,
                          @NotBlank @Size(max = 500) String reason, Integer expectedVersion, String previewToken,
                          @Size(max = 100) Map<String,String> actionScopes) {
        public Command(Action action, UUID assignmentId, UUID profileId, Kind kind, String scope,
                       Set<UUID> scopeIds, LocalDateTime expiresAt, String reason, Integer expectedVersion, String previewToken) {
            this(action, assignmentId, profileId, kind, scope, scopeIds, expiresAt, reason,
                    expectedVersion, previewToken, Map.of());
        }
        public Command {
            actionScopes = actionScopes == null ? Map.of() : Map.copyOf(actionScopes);
            scopeIds = scopeIds == null ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(scopeIds));
        }
    }
    public record Assignment(UUID id, UUID profileId, String displayName, int version, Kind kind,
                             String scope, Set<UUID> scopeIds, LocalDateTime validFrom, LocalDateTime expiresAt,
                             boolean active, boolean canRevoke, boolean upgradeAvailable, String summary) {}
    public record Option(UUID profileId, String displayName, int version, List<String> scopes,
                         boolean canAssign, boolean canDelegate, List<String> permissions,
                         List<ActionRange> ranges, String summary) {}
    public record ActionRange(String permissionName, String displayName, List<String> scopes) {}
    public record Source(String permissionName, String displayName, String source, String scope,
                         Set<UUID> scopeIds, LocalDateTime expiresAt, boolean active) {}
    public record View(List<Assignment> assignments, List<Option> options, List<Source> sources,
                       List<String> suggestions, boolean canAssign, boolean canDelegate) {}
    public record Preview(String previewToken, List<String> impacts, List<Source> sources) {}
    public record Diagnosis(boolean allowed, List<String> reasons) {}
}
