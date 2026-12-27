package com.nextturn.repository.appointment;

import com.nextturn.entity.TenantAppointment;
import com.nextturn.enums.AppointmentStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * Spring Data JPA repository for {@link TenantAppointment} in the tenant-isolated schema.
 */
@Repository
public interface TenantAppointmentRepository extends JpaRepository<TenantAppointment, String> {

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot
        LEFT JOIN FETCH a.requestedProvider
        WHERE a.id = :id
    """)
    Optional<TenantAppointment> findByIdWithDetails(@Param("id") String id);

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot
        LEFT JOIN FETCH a.requestedProvider
        WHERE LOWER(a.appointmentCode) = LOWER(:appointmentCode)
          AND a.customerPhone = :customerPhone
    """)
    Optional<TenantAppointment> findByAppointmentCodeAndCustomerPhone(
            @Param("appointmentCode") String appointmentCode,
            @Param("customerPhone") String customerPhone
    );

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot
        LEFT JOIN FETCH a.requestedProvider
        WHERE LOWER(a.appointmentCode) = LOWER(:appointmentCode)
    """)
    Optional<TenantAppointment> findByAppointmentCodeIgnoreCase(@Param("appointmentCode") String appointmentCode);

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot
        LEFT JOIN FETCH a.requestedProvider
        WHERE a.qrToken = :qrToken
    """)
    Optional<TenantAppointment> findByQrToken(@Param("qrToken") String qrToken);

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE a.userId = :userId
        ORDER BY s.workDate DESC, s.slotStart DESC, a.createdAt DESC
    """)
    List<TenantAppointment> findByUserIdWithDetails(@Param("userId") String userId);

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        ORDER BY s.workDate DESC, s.slotStart DESC, a.createdAt DESC
    """)
    List<TenantAppointment> findAllWithDetails();

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE s.workDate = :workDate
          AND a.status = :status
        ORDER BY s.workDate DESC, s.slotStart DESC, a.createdAt DESC
    """)
    List<TenantAppointment> findByWorkDateAndStatusWithDetails(
            @Param("workDate") java.time.LocalDate workDate,
            @Param("status") AppointmentStatus status
    );

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE s.workDate = :workDate
        ORDER BY s.workDate DESC, s.slotStart DESC, a.createdAt DESC
    """)
    List<TenantAppointment> findByWorkDateWithDetails(@Param("workDate") java.time.LocalDate workDate);

    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE a.status = :status
        ORDER BY s.workDate DESC, s.slotStart DESC, a.createdAt DESC
    """)
    List<TenantAppointment> findByStatusWithDetails(@Param("status") AppointmentStatus status);

    boolean existsByAppointmentCodeIgnoreCase(String appointmentCode);

    long countByAppointmentCodeStartingWith(String prefix);

    boolean existsBySlotIdAndCustomerPhoneAndStatusIn(
            String slotId,
            String customerPhone,
            List<AppointmentStatus> statuses
    );

    /**
     * Fetches confirmed appointments that still have at least one reminder milestone pending (REQ-NOTI-01).
     */
    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE a.status = 'CONFIRMED'
          AND (a.reminder24hSent = false OR a.reminder1hSent = false)
        ORDER BY s.workDate ASC, s.slotStart ASC
    """)
    List<TenantAppointment> findConfirmedAppointmentsPendingReminder();

    /**
     * Fetches appointments scheduled within a date window for cancellation analytics (REQ-DASHBOARD-01/02).
     */
    @Query("""
        SELECT a FROM TenantAppointment a
        LEFT JOIN FETCH a.service
        LEFT JOIN FETCH a.slot s
        LEFT JOIN FETCH a.requestedProvider
        WHERE s.workDate BETWEEN :fromDate AND :toDate
    """)
    List<TenantAppointment> findBySlotWorkDateBetweenWithDetails(
            @Param("fromDate") java.time.LocalDate fromDate,
            @Param("toDate") java.time.LocalDate toDate
    );
}
