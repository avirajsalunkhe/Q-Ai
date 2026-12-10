package com.qai.audit.web;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.AuditEventView;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Audit")
@SecurityRequirement(name = "bearer")
public class AuditController {

    private final AuditService audit;
    private final ProjectAccess access;

    public AuditController(AuditService audit, ProjectAccess access) {
        this.audit = audit;
        this.access = access;
    }

    @GetMapping("/api/v1/projects/{projectId}/audit")
    @Operation(
        summary = "Project audit trail, newest first (filter by action prefix, e.g. credential.)"
    )
    public PageResponse<AuditEventView> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Size(max = 100) String action,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        access.require(projectId, Permission.AUDIT_READ);
        return audit.listForProject(projectId, action, page, size);
    }
}
