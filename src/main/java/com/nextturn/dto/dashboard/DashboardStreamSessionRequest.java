package com.nextturn.dto.dashboard;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Optional body for {@code POST .../overview/stream-session}.
 * <p>
 * A Bearer JWT is the usual means of authentication; a single-use bootstrap {@code streamToken}
 * (minted via {@code POST .../overview/stream-token} or supplied as {@code ?streamToken=...}) is an
 * alternative for clients that cannot send an {@code Authorization} header on the bootstrap call.
 *
 * @param streamToken optional single-use bootstrap token
 */
@Schema(description = "Optional bootstrap token for issuing a Dashboard SSE session cookie")
public record DashboardStreamSessionRequest(
        @Size(max = 256, message = "streamToken must not exceed 256 characters")
        @Schema(description = "Single-use bootstrap stream token minted via POST .../overview/stream-token")
        String streamToken
) {
}