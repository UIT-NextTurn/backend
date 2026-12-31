package com.nextturn.dto.tenant;

import com.nextturn.entity.CentralAllowedDomain;
import com.nextturn.util.WidgetOriginUtil;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Representation of a registered allowed domain entry in {@code central__allowed_domains}.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "Whitelisted origin domain entry permitted to embed a tenant's booking widget")
public class WidgetAllowedDomainResponse {

    @Schema(description = "Allowed domain record UUID")
    private String id;

    @Schema(description = "Stored domain or origin value", example = "https://clinic-saigon.vn")
    private String domainName;

    @Schema(description = "Normalized CSP-safe origin (scheme://host[:port])", example = "https://clinic-saigon.vn")
    private String normalizedOrigin;

    @Schema(description = "Creation timestamp")
    private LocalDateTime createdAt;

    public static WidgetAllowedDomainResponse fromEntity(CentralAllowedDomain entity) {
        if (entity == null) {
            return null;
        }
        return WidgetAllowedDomainResponse.builder()
                .id(entity.getId())
                .domainName(entity.getDomainName())
                .normalizedOrigin(WidgetOriginUtil.toCspOrigin(entity.getDomainName()))
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
