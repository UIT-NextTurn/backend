package com.nextturn.repository.calendar;

import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.TimeSlotStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for {@link TenantTimeSlot} managing capacity booking windows.
 */
@Repository
public interface TenantTimeSlotRepository extends JpaRepository<TenantTimeSlot, String> {

    @Query("SELECT ts FROM TenantTimeSlot ts JOIN FETCH ts.service s WHERE ts.service.id = :serviceId AND ts.workDate = :workDate ORDER BY ts.slotStart ASC")
    List<TenantTimeSlot> findByServiceIdAndWorkDateOrderBySlotStartAsc(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate
    );

    @Query("SELECT ts FROM TenantTimeSlot ts JOIN FETCH ts.service s WHERE ts.service.id = :serviceId AND ts.workDate = :workDate AND ts.status = :status ORDER BY ts.slotStart ASC")
    List<TenantTimeSlot> findByServiceIdAndWorkDateAndStatusOrderBySlotStartAsc(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("status") TimeSlotStatus status
    );

    /**
     * Returns sorted distinct dates within {@code [fromDate, toDate]} that have at least one
     * {@code AVAILABLE} slot with remaining capacity ({@code capacityPerSlot > bookedCount})
     * satisfying the lead-time threshold {@code (earliestDate, earliestTime)}.
     * Uses {@code idx_tenant__slots_query (service_id, work_date, status)}.
     */
    @Query("""
        SELECT DISTINCT ts.workDate
        FROM TenantTimeSlot ts
        WHERE ts.service.id = :serviceId
          AND ts.workDate >= :fromDate
          AND ts.workDate <= :toDate
          AND ts.status = :status
          AND ts.capacityPerSlot > ts.bookedCount
          AND (ts.workDate > :earliestDate OR ts.slotStart >= :earliestTime)
        ORDER BY ts.workDate ASC
    """)
    List<LocalDate> findAvailableDatesInRange(
            @Param("serviceId") String serviceId,
            @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate,
            @Param("status") TimeSlotStatus status,
            @Param("earliestDate") LocalDate earliestDate,
            @Param("earliestTime") LocalTime earliestTime
    );

    @Query("SELECT ts FROM TenantTimeSlot ts WHERE ts.service.id = :serviceId AND ts.workDate = :workDate AND ts.slotStart = :slotStart AND ts.slotEnd = :slotEnd")
    Optional<TenantTimeSlot> findByServiceIdAndWorkDateAndSlotStartAndSlotEnd(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("slotStart") LocalTime slotStart,
            @Param("slotEnd") LocalTime slotEnd
    );

    @Query("SELECT ts FROM TenantTimeSlot ts WHERE ts.service.id = :serviceId AND ts.workDate = :workDate AND ts.slotStart >= :windowStart AND ts.slotEnd <= :windowEnd")
    List<TenantTimeSlot> findSlotsInWindow(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("windowStart") LocalTime windowStart,
            @Param("windowEnd") LocalTime windowEnd
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT ts FROM TenantTimeSlot ts WHERE ts.id = :id")
    Optional<TenantTimeSlot> findByIdForUpdate(@Param("id") String id);

    Optional<TenantTimeSlot> findByHoldingToken(String holdingToken);

    /**
     * Fetches a bounded batch of expired {@code HOLDING} slots using {@code FOR UPDATE SKIP LOCKED}
     * ({@code jakarta.persistence.lock.timeout = -2}) so cleanup workers skip rows actively locked
     * by concurrent {@code holdSlot}/{@code confirmSlot} transactions and avoid duplicate processing
     * across multiple backend instances.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
    @Query("""
        SELECT ts FROM TenantTimeSlot ts
        WHERE ts.status = 'HOLDING'
          AND ts.holdingExpiresAt < :now
        ORDER BY ts.holdingExpiresAt ASC
    """)
    List<TenantTimeSlot> findExpiredHoldingSlots(@Param("now") LocalDateTime now, Pageable pageable);

    @Query("""
        SELECT COALESCE(SUM(ts.bookedCount), 0) FROM TenantTimeSlot ts
        WHERE ts.service.id = :serviceId
          AND ts.workDate = :workDate
          AND ts.slotStart >= :start
          AND ts.slotEnd <= :end
    """)
    long sumBookedCountInWindow(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("start") LocalTime start,
            @Param("end") LocalTime end
    );

    @Query("""
        SELECT COUNT(ts) FROM TenantTimeSlot ts
        WHERE ts.service.id = :serviceId
          AND ts.workDate = :workDate
          AND ts.slotStart >= :start
          AND ts.slotEnd <= :end
          AND (ts.status = 'BOOKED' OR ts.bookedCount > 0)
    """)
    long countBookedSlotsInWindow(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("start") LocalTime start,
            @Param("end") LocalTime end
    );
}

