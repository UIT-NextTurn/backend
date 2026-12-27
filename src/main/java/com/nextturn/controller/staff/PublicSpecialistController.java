package com.nextturn.controller.staff;

import com.nextturn.constant.StaffEndpointConstant;
import com.nextturn.constant.TenantHeaderConstant;
import com.nextturn.controller.BaseController;
import com.nextturn.dto.BaseResponse;
import com.nextturn.dto.staff.PublicSpecialistAvailabilityResponse;
import com.nextturn.dto.staff.PublicSpecialistResponse;
import com.nextturn.service.staff.PublicSpecialistQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * Public, unauthenticated endpoint exposing PII-free SPECIALIST options for the
 * customer booking picker when the tenant enables optional specialist selection.
 */
@RestController
@RequestMapping(StaffEndpointConstant.PUBLIC_SPECIALISTS_BASE)
@Tag(name = "Public Specialist Directory", description = "Public / Customer endpoint for listing bookable specialists (display-safe fields only)")
public class PublicSpecialistController extends BaseController {

    private final PublicSpecialistQueryService publicSpecialistQueryService;

    public PublicSpecialistController(PublicSpecialistQueryService publicSpecialistQueryService) {
        this.publicSpecialistQueryService = publicSpecialistQueryService;
    }

    @GetMapping
    @Operation(
            summary = "Liệt kê chuyên viên có thể chọn khi đặt hẹn",
            description = "Returns ACTIVE, non-deleted SPECIALIST staff with a scheduled shift for the service on the "
                    + "requested date. Returns an empty list when the tenant has specialist selection disabled. "
                    + "Only id, staffCode, and fullName are exposed (no contact details)."
    )
    public ResponseEntity<BaseResponse<List<PublicSpecialistResponse>>> getPublicSpecialists(
            @Parameter(description = "Mã định danh cơ sở (header)")
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @Parameter(description = "Mã định danh cơ sở (query param)")
            @RequestParam(required = false) String tenantCode,
            @Parameter(description = "Service UUID", required = true)
            @RequestParam String serviceId,
            @Parameter(description = "Target work date (YYYY-MM-DD)", required = true)
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        List<PublicSpecialistResponse> specialists =
                publicSpecialistQueryService.listEligibleSpecialists(serviceId, date);
        return ResponseEntity.ok(BaseResponse.ok(
                "Lấy danh sách chuyên viên khả dụng thành công", specialists));
    }

    @GetMapping("/availability")
    @Operation(
            summary = "Liệt kê chuyên viên và danh sách ngày khả dụng trong khoảng ngày",
            description = "Returns ACTIVE, non-deleted SPECIALIST staff and their sorted scheduled dates for the service "
                    + "within [fromDate, toDate], capped to the tenant booking window (at most 60 inclusive dates). "
                    + "Returns an empty list when the tenant has specialist selection disabled. "
                    + "Only id, staffCode, fullName, and availableDates are exposed (no contact details)."
    )
    public ResponseEntity<BaseResponse<List<PublicSpecialistAvailabilityResponse>>> getPublicSpecialistsInRange(
            @Parameter(description = "Mã định danh cơ sở (header)")
            @RequestHeader(value = TenantHeaderConstant.X_TENANT_CODE_HEADER, required = false) String headerTenantCode,
            @Parameter(description = "Mã định danh cơ sở (query param)")
            @RequestParam(required = false) String tenantCode,
            @Parameter(description = "Service UUID", required = true)
            @RequestParam String serviceId,
            @Parameter(description = "Inclusive start work date (YYYY-MM-DD)", required = true)
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @Parameter(description = "Inclusive end work date (YYYY-MM-DD)", required = true)
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate toDate
    ) {
        ensureTenantContext(headerTenantCode, tenantCode);
        List<PublicSpecialistAvailabilityResponse> specialists =
                publicSpecialistQueryService.listEligibleSpecialistsInRange(serviceId, fromDate, toDate);
        return ResponseEntity.ok(BaseResponse.ok(
                "Lấy danh sách chuyên viên khả dụng thành công", specialists));
    }
}
