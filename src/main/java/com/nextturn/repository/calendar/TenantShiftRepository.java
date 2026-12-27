package com.nextturn.repository.calendar;

import com.nextturn.entity.TenantShift;
import com.nextturn.enums.ShiftStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for {@link TenantShift} managing operational staff work schedules.
 */
@Repository
public interface TenantShiftRepository extends JpaRepository<TenantShift, String> {

    @Query("SELECT s FROM TenantShift s LEFT JOIN FETCH s.staff LEFT JOIN FETCH s.service WHERE s.id = :id")
    Optional<TenantShift> findByIdWithDetails(@Param("id") String id);

    /**
     * Checks if staff member already has an overlapping active shift on the given date.
     * Two intervals [S1, E1) and [S2, E2) overlap if S1 < E2 and E1 > S2.
     */
    @Query("""
        SELECT s FROM TenantShift s
        WHERE s.staff.id = :staffId
          AND s.workDate = :workDate
          AND s.status != 'CANCELLED'
          AND s.shiftStart < :shiftEnd
          AND s.shiftEnd > :shiftStart
        ORDER BY s.shiftStart ASC
    """)
    List<TenantShift> findOverlappingShifts(
            @Param("staffId") String staffId,
            @Param("workDate") LocalDate workDate,
            @Param("shiftStart") LocalTime shiftStart,
            @Param("shiftEnd") LocalTime shiftEnd
    );

    /**
     * Checks for overlapping active shifts for the staff member excluding a specific shift ID during adjustment.
     */
    @Query("""
        SELECT s FROM TenantShift s
        WHERE s.staff.id = :staffId
          AND s.workDate = :workDate
          AND s.id != :excludedShiftId
          AND s.status != 'CANCELLED'
          AND s.shiftStart < :shiftEnd
          AND s.shiftEnd > :shiftStart
        ORDER BY s.shiftStart ASC
    """)
    List<TenantShift> findOverlappingShiftsExcludingShift(
            @Param("staffId") String staffId,
            @Param("workDate") LocalDate workDate,
            @Param("shiftStart") LocalTime shiftStart,
            @Param("shiftEnd") LocalTime shiftEnd,
            @Param("excludedShiftId") String excludedShiftId
    );

    /**
     * Counts active, non-deleted staff scheduled to work during a specific service time slot window.
     */
    @Query("""
        SELECT COUNT(DISTINCT s.staff.id) FROM TenantShift s
        JOIN s.staff st
        WHERE s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND st.status = 'ACTIVE'
          AND st.isDeleted = false
          AND s.shiftStart <= :slotStart
          AND s.shiftEnd >= :slotEnd
    """)
    int countActiveStaffCoveringSlot(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("slotStart") LocalTime slotStart,
            @Param("slotEnd") LocalTime slotEnd
    );

    /**
     * Finds active shifts covering a specific time slot window.
     */
    @Query("""
        SELECT s FROM TenantShift s
        JOIN FETCH s.staff st
        WHERE s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND st.status = 'ACTIVE'
          AND st.isDeleted = false
          AND s.shiftStart <= :slotStart
          AND s.shiftEnd >= :slotEnd
    """)
    List<TenantShift> findActiveShiftsCoveringSlot(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("slotStart") LocalTime slotStart,
            @Param("slotEnd") LocalTime slotEnd
    );

    /**
     * Finds all shifts for a staff member within a date range.
     */
    List<TenantShift> findByStaffIdAndWorkDateBetweenOrderByWorkDateAscShiftStartAsc(
            String staffId,
            LocalDate startDate,
            LocalDate endDate
    );

    /**
     * Multi-criteria search for shifts.
     */
    @Query("""
        SELECT s FROM TenantShift s
        LEFT JOIN FETCH s.staff st
        LEFT JOIN FETCH s.service sv
        WHERE (:workDate IS NULL OR s.workDate = :workDate)
          AND (:startDate IS NULL OR s.workDate >= :startDate)
          AND (:endDate IS NULL OR s.workDate <= :endDate)
          AND (:staffId IS NULL OR s.staff.id = :staffId)
          AND (:serviceId IS NULL OR s.service.id = :serviceId)
          AND (:status IS NULL OR s.status = :status)
        ORDER BY s.workDate ASC, s.shiftStart ASC
    """)
    List<TenantShift> searchShifts(
            @Param("workDate") LocalDate workDate,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            @Param("staffId") String staffId,
            @Param("serviceId") String serviceId,
            @Param("status") ShiftStatus status
    );

    /**
     * Finds distinct active certified SPECIALIST staff currently within an active SCHEDULED shift
     * for the requested service on {@code workDate} at {@code currentTime} (REQ-QC-01, REQ-QC-02).
     */
    @Query("""
        SELECT DISTINCT st FROM TenantShift s
        JOIN s.staff st
        WHERE s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND s.shiftStart <= :currentTime
          AND s.shiftEnd > :currentTime
          AND st.role = 'SPECIALIST'
          AND st.status = 'ACTIVE'
          AND st.isDeleted = false
          AND EXISTS (
              SELECT 1 FROM TenantStaffServiceAssignment ssa
              WHERE ssa.staff.id = st.id AND ssa.service.id = :serviceId
          )
        ORDER BY st.staffCode ASC
    """)
    List<com.nextturn.entity.TenantStaff> findActiveSpecialistsInShiftForService(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("currentTime") LocalTime currentTime
    );

    /**
     * Finds eligible, active SPECIALIST staff assigned to the service with a SCHEDULED shift
     * anywhere on {@code workDate} (used when a customer picks a preferred specialist while booking).
     */
    @Query("""
        SELECT DISTINCT st FROM TenantShift s
        JOIN s.staff st
        WHERE s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND st.role = 'SPECIALIST'
          AND st.status = 'ACTIVE'
          AND st.isDeleted = false
          AND EXISTS (
              SELECT 1 FROM TenantStaffServiceAssignment ssa
              WHERE ssa.staff.id = st.id AND ssa.service.id = :serviceId
          )
        ORDER BY st.staffCode ASC
    """)
    List<com.nextturn.entity.TenantStaff> findEligibleSpecialistsForServiceOnDate(
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate
    );

    /**
     * Finds eligible, active SPECIALIST staff and their scheduled work dates across an inclusive
     * date range {@code [fromDate, toDate]} using {@code idx_tenant__shifts_date_service (work_date, service_id)}.
     * Applies the exact same active, non-deleted, scheduled shift, and service assignment predicates
     * as {@link #findEligibleSpecialistsForServiceOnDate(String, LocalDate)}.
     */
    @Query("""
        SELECT DISTINCT new com.nextturn.dto.staff.PublicSpecialistDateRow(
            st.id, st.staffCode, st.fullName, s.workDate
        )
        FROM TenantShift s
        JOIN s.staff st
        WHERE s.workDate >= :fromDate
          AND s.workDate <= :toDate
          AND s.service.id = :serviceId
          AND s.status = 'SCHEDULED'
          AND st.role = 'SPECIALIST'
          AND st.status = 'ACTIVE'
          AND st.isDeleted = false
          AND EXISTS (
              SELECT 1 FROM TenantStaffServiceAssignment ssa
              WHERE ssa.staff.id = st.id AND ssa.service.id = :serviceId
          )
        ORDER BY st.staffCode ASC, s.workDate ASC
    """)
    List<com.nextturn.dto.staff.PublicSpecialistDateRow> findEligibleSpecialistDatesInRange(
            @Param("serviceId") String serviceId,
            @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate
    );

    /**
     * Checks a staff member has a SCHEDULED shift for the service on {@code workDate} that fully
     * covers the appointment slot window.
     */
    @Query("""
        SELECT COUNT(s) > 0 FROM TenantShift s
        WHERE s.staff.id = :staffId
          AND s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND s.shiftStart <= :slotStart
          AND s.shiftEnd >= :slotEnd
    """)
    boolean existsScheduledShiftCoveringSlot(
            @Param("staffId") String staffId,
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("slotStart") LocalTime slotStart,
            @Param("slotEnd") LocalTime slotEnd
    );

    /**
     * Checks a staff member has a SCHEDULED shift for the service on {@code workDate} whose end
     * has not yet passed at {@code currentTime}. Used for best-effort check-in pre-assignment,
     * which tolerates early arrival before the shift start.
     */
    @Query("""
        SELECT COUNT(s) > 0 FROM TenantShift s
        WHERE s.staff.id = :staffId
          AND s.service.id = :serviceId
          AND s.workDate = :workDate
          AND s.status = 'SCHEDULED'
          AND s.shiftEnd > :currentTime
    """)
    boolean existsScheduledShiftNotEndedOnDate(
            @Param("staffId") String staffId,
            @Param("serviceId") String serviceId,
            @Param("workDate") LocalDate workDate,
            @Param("currentTime") LocalTime currentTime
    );
}

