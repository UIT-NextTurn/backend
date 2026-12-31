package com.nextturn.dto.tenant;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request payload to register an authorized business website origin for embedding the NextTurn widget.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Request payload to add a whitelisted website origin for embedded widget integration")
public class AddWidgetAllowedDomainRequest {

    @NotBlank(message = "Địa chỉ gốc (origin) trang web là bắt buộc")
    @Size(max = 255, message = "Địa chỉ gốc không được vượt quá 255 ký tự")
    @Schema(
            description = "Authorized business website origin in strict scheme://host[:port] format (https:// required except http://localhost[:port])",
            example = "https://clinic-saigon.vn",
            requiredMode = Schema.RequiredMode.REQUIRED
    )
    private String domainName;
}
