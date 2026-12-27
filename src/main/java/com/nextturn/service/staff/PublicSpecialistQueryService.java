package com.nextturn.service.staff;

import com.nextturn.dto.staff.PublicSpecialistAvailabilityResponse;
import com.nextturn.dto.staff.PublicSpecialistResponse;

import java.time.LocalDate;
import java.util.List;

/**
 * Public, PII-free query contract for listing specialists a customer may request
 * during online booking when the tenant has enabled {@code OPTIONAL} specialist selection.
 */
public interface PublicSpecialistQueryService {

    /**
     * Lists active, non-deleted SPECIALIST staff with a scheduled shift for the service on the
     * requested date. Returns an empty list when specialist selection is disabled ({@code NONE}).
     *
     * @param serviceId service UUID
     * @param date      target work date
     * @return public specialist options (id, staffCode, fullName only)
     */
    List<PublicSpecialistResponse> listEligibleSpecialists(String serviceId, LocalDate date);

    /**
     * Lists active, non-deleted SPECIALIST staff and their sorted eligible dates across an
     * inclusive booking window {@code [fromDate, toDate]}, capped to the tenant's booking window
     * (at most 60 inclusive dates). Returns an empty list when specialist selection is disabled ({@code NONE}).
     *
     * @param serviceId service UUID
     * @param fromDate  inclusive start date
     * @param toDate    inclusive end date
     * @return public specialist options with sorted {@code availableDates} (no contact details)
     */
    List<PublicSpecialistAvailabilityResponse> listEligibleSpecialistsInRange(
            String serviceId,
            LocalDate fromDate,
            LocalDate toDate
    );
}
