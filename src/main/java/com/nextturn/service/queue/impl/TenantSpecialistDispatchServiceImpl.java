package com.nextturn.service.queue.impl;

import com.nextturn.dto.queue.SpecialistLoadResponse;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantStaff;
import com.nextturn.exception.queue.QueueErrorCode;
import com.nextturn.exception.queue.QueueException;
import com.nextturn.repository.appointment.TenantAppointmentRepository;
import com.nextturn.repository.calendar.TenantShiftRepository;
import com.nextturn.repository.ticket.TenantQueueTicketRepository;
import com.nextturn.service.queue.TenantSpecialistDispatchService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Default implementation of {@link TenantSpecialistDispatchService} checking live specialist availability
 * within active shifts, respecting imminent appointment reservation windows, and balancing handoffs
 * across certified specialists (REQ-QC-01, REQ-QC-02).
 */
@Component
public class TenantSpecialistDispatchServiceImpl implements TenantSpecialistDispatchService {

    private static final long MAX_CONCURRENT_SERVING_C_MAX = 1L;
    private static final int DEFAULT_RESERVATION_LEAD_MINUTES = 15;
    private static final int RESERVATION_GRACE_MINUTES = 10;

    private final TenantShiftRepository shiftRepository;
    private final TenantQueueTicketRepository ticketRepository;
    private final TenantAppointmentRepository appointmentRepository;

    @Autowired
    public TenantSpecialistDispatchServiceImpl(
            TenantShiftRepository shiftRepository,
            TenantQueueTicketRepository ticketRepository,
            @Autowired(required = false) TenantAppointmentRepository appointmentRepository
    ) {
        this.shiftRepository = shiftRepository;
        this.ticketRepository = ticketRepository;
        this.appointmentRepository = appointmentRepository;
    }

    /**
     * Backward-compatible constructor for unit tests.
     */
    public TenantSpecialistDispatchServiceImpl(
            TenantShiftRepository shiftRepository,
            TenantQueueTicketRepository ticketRepository
    ) {
        this(shiftRepository, ticketRepository, null);
    }

    @Override
    public void assertSpecialistCapacityAvailable(TenantService service, LocalDate workDate, LocalTime currentTime) {
        if (service == null || shiftRepository == null) {
            return;
        }
        List<TenantStaff> activeSpecialists = shiftRepository.findActiveSpecialistsInShiftForService(
                service.getId(), workDate, currentTime
        );
        if (activeSpecialists.isEmpty()) {
            throw new QueueException(
                    QueueErrorCode.NO_AVAILABLE_SPECIALIST,
                    String.format(QueueErrorCode.NO_AVAILABLE_SPECIALIST.message(), service.getServiceName())
            );
        }

        Map<String, Long> servingCounts = toCountMap(ticketRepository.countServingTicketsGroupedByProvider(workDate));
        boolean hasFreeSpecialist = activeSpecialists.stream()
                .anyMatch(st -> servingCounts.getOrDefault(st.getId(), 0L) < MAX_CONCURRENT_SERVING_C_MAX);

        if (!hasFreeSpecialist) {
            throw new QueueException(
                    QueueErrorCode.NO_AVAILABLE_SPECIALIST,
                    String.format(QueueErrorCode.NO_AVAILABLE_SPECIALIST.message(), service.getServiceName())
            );
        }
    }

    @Override
    public TenantStaff selectOrValidateSpecialist(
            String serviceId,
            String requestedProviderId,
            LocalDate workDate,
            LocalTime currentTime
    ) {
        return selectOrValidateSpecialist(
                serviceId, requestedProviderId, workDate, currentTime, DEFAULT_RESERVATION_LEAD_MINUTES, null
        );
    }

    @Override
    public TenantStaff selectOrValidateSpecialist(
            String serviceId,
            String requestedProviderId,
            LocalDate workDate,
            LocalTime currentTime,
            Integer serviceDurationMinutes,
            String excludedAppointmentId
    ) {
        List<TenantStaff> activeSpecialists = shiftRepository.findActiveSpecialistsInShiftForService(
                serviceId, workDate, currentTime
        );
        Map<String, Long> servingCounts = toCountMap(ticketRepository.countServingTicketsGroupedByProvider(workDate));
        Set<String> reservedProviderIds = findReservedProviderIds(
                workDate, currentTime, serviceDurationMinutes, excludedAppointmentId
        );

        if (requestedProviderId != null && !requestedProviderId.isBlank()) {
            String targetId = requestedProviderId.trim();
            TenantStaff target = activeSpecialists.stream()
                    .filter(st -> st.getId().equals(targetId))
                    .findFirst()
                    .orElseThrow(() -> new QueueException(QueueErrorCode.SPECIALIST_NOT_AVAILABLE));

            if (servingCounts.getOrDefault(target.getId(), 0L) >= MAX_CONCURRENT_SERVING_C_MAX
                    || reservedProviderIds.contains(target.getId())) {
                throw new QueueException(QueueErrorCode.SPECIALIST_NOT_AVAILABLE);
            }
            return target;
        }

        Map<String, Long> handledCounts = toCountMap(ticketRepository.countHandledTicketsGroupedByProvider(workDate));
        return activeSpecialists.stream()
                .filter(st -> servingCounts.getOrDefault(st.getId(), 0L) < MAX_CONCURRENT_SERVING_C_MAX)
                .filter(st -> !reservedProviderIds.contains(st.getId()))
                .min(Comparator
                        .comparingLong((TenantStaff st) -> handledCounts.getOrDefault(st.getId(), 0L))
                        .thenComparing(st -> st.getStaffCode() != null ? st.getStaffCode() : ""))
                .orElseThrow(() -> new QueueException(QueueErrorCode.SPECIALIST_NOT_AVAILABLE));
    }

    private Set<String> findReservedProviderIds(
            LocalDate workDate,
            LocalTime currentTime,
            Integer serviceDurationMinutes,
            String excludedAppointmentId
    ) {
        if (appointmentRepository == null || workDate == null || currentTime == null) {
            return Set.of();
        }
        int leadMinutes = (serviceDurationMinutes != null && serviceDurationMinutes > 0)
                ? Math.max(DEFAULT_RESERVATION_LEAD_MINUTES, serviceDurationMinutes)
                : DEFAULT_RESERVATION_LEAD_MINUTES;

        LocalTime earliestSlotStart = currentTime.isBefore(LocalTime.MIN.plusMinutes(RESERVATION_GRACE_MINUTES))
                ? LocalTime.MIN
                : currentTime.minusMinutes(RESERVATION_GRACE_MINUTES);
        LocalTime latestSlotStart = currentTime.isAfter(LocalTime.MAX.minusMinutes(leadMinutes))
                ? LocalTime.MAX
                : currentTime.plusMinutes(leadMinutes);

        List<String> reserved = appointmentRepository.findReservedProviderIdsForWindow(
                workDate, earliestSlotStart, latestSlotStart, excludedAppointmentId
        );
        if (reserved == null || reserved.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(reserved);
    }

    @Override
    public List<SpecialistLoadResponse> getSpecialistWorkloads(String serviceId, LocalDate workDate, LocalTime currentTime) {
        if (serviceId == null || serviceId.isBlank() || shiftRepository == null) {
            return List.of();
        }
        List<TenantStaff> activeSpecialists = shiftRepository.findActiveSpecialistsInShiftForService(
                serviceId.trim(), workDate, currentTime
        );
        Map<String, Long> servingCounts = toCountMap(ticketRepository.countServingTicketsGroupedByProvider(workDate));
        Map<String, Long> handledCounts = toCountMap(ticketRepository.countHandledTicketsGroupedByProvider(workDate));

        return activeSpecialists.stream()
                .map(st -> {
                    long busy = servingCounts.getOrDefault(st.getId(), 0L);
                    return SpecialistLoadResponse.builder()
                            .staffId(st.getId())
                            .staffCode(st.getStaffCode())
                            .fullName(st.getFullName())
                            .busyServingCount(busy)
                            .servedCountToday(handledCounts.getOrDefault(st.getId(), 0L))
                            .available(busy < MAX_CONCURRENT_SERVING_C_MAX)
                            .build();
                })
                .toList();
    }

    private Map<String, Long> toCountMap(List<Object[]> rows) {
        Map<String, Long> map = new HashMap<>();
        if (rows == null) {
            return map;
        }
        for (Object[] row : rows) {
            if (row != null && row.length >= 2 && row[0] != null && row[1] != null) {
                map.put(row[0].toString(), ((Number) row[1]).longValue());
            }
        }
        return map;
    }
}
