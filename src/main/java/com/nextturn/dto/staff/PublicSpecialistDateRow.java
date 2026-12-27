package com.nextturn.dto.staff;

import java.time.LocalDate;

/**
 * Minimal, PII-free JPQL projection row for a scheduled specialist work date.
 */
public record PublicSpecialistDateRow(
        String id,
        String staffCode,
        String fullName,
        LocalDate workDate
) {
}
