package com.pro.ereportbacken.controller;

import com.pro.ereportbacken.model.dto.PositionDTO.*;
import com.pro.ereportbacken.service.PositionService;
import com.pro.ereportbacken.service.PositionDiagnosisService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/users/{userId}/positions")
@PreAuthorize("hasAuthority('user:authorization:view') and hasAuthority('user:manage:view')")
public class AdminPositionController {
    private final PositionService positions;
    private final PositionDiagnosisService diagnostics;

    @GetMapping
    public View view(@PathVariable UUID userId) {
        return positions.view(userId);
    }

    @PostMapping("/preview")
    public Preview preview(@PathVariable UUID userId, @RequestBody @Valid Command request) {
        return positions.preview(userId, request);
    }

    @PostMapping
    public View apply(@PathVariable UUID userId, @RequestBody @Valid Command request) {
        return positions.apply(userId, request);
    }

    @GetMapping("/diagnose")
    public Diagnosis diagnose(@PathVariable UUID userId, @RequestParam String permissionName,
                              @RequestParam(required = false) UUID workOrderId,
                              @RequestParam(required = false) UUID targetUserId) {
        return diagnostics.diagnose(userId, permissionName, workOrderId, targetUserId);
    }
}
