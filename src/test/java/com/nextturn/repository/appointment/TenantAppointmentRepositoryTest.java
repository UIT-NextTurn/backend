package com.nextturn.repository.appointment;

import com.nextturn.entity.TenantAppointment;
import com.nextturn.entity.TenantService;
import com.nextturn.entity.TenantTimeSlot;
import com.nextturn.enums.AppointmentStatus;
import com.nextturn.enums.ServiceStatus;
import com.nextturn.enums.TimeSlotStatus;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JPA repository tests verifying SQL-level filtering on {@code slot.work_date} and
 * {@code appointment.status}, sort ordering, and constant result size/latency as historical
 * appointments grow across many days.
 */
@DataJpaTest
class TenantAppointmentRepositoryTest {

    @Autowired
    private TenantAppointmentRepository appointmentRepository;

    @Autowired
    private EntityManager entityManager;

    private TenantService service;
    private int sequence;

    @BeforeEach
    void setUp() {
        sequence = 0;
        service = TenantService.builder()
                .id(UUID.randomUUID().toString())
                .serviceCode("SVC-" + UUID.randomUUID().toString().substring(0, 8))
                .serviceName("General Consultation " + UUID.randomUUID().toString().substring(0, 6))
                .standardDuration(15)
                .price(new BigDecimal("150000.00"))
                .status(ServiceStatus.ACTIVE)
                .isDeleted(false)
                .build();
        entityManager.persist(service);
        entityManager.flush();
    }

    private TenantTimeSlot persistSlot(LocalDate workDate, LocalTime start) {
        TenantTimeSlot slot = TenantTimeSlot.builder()
                .id(UUID.randomUUID().toString())
                .service(service)
                .workDate(workDate)
                .slotStart(start)
                .slotEnd(start.plusMinutes(15))
                .capacityPerSlot(5)
                .bookedCount(1)
                .status(TimeSlotStatus.AVAILABLE)
                .build();
        entityManager.persist(slot);
        return slot;
    }

    private TenantAppointment persistAppointment(TenantTimeSlot slot, AppointmentStatus status) {
        sequence++;
        TenantAppointment appointment = TenantAppointment.builder()
                .id(UUID.randomUUID().toString())
                .appointmentCode(String.format("APT-%s-%05d", slot.getWorkDate().toString().replace("-", ""), sequence))
                .service(service)
                .slot(slot)
                .customerName("Customer " + sequence)
                .customerPhone(String.format("09%08d", sequence))
                .qrToken("qr-" + UUID.randomUUID())
                .status(status)
                .build();
        entityManager.persist(appointment);
        return appointment;
    }

    @Test
    @DisplayName("Filtered queries filter in SQL by workDate and status and preserve workDate DESC, slotStart DESC, createdAt DESC order")
    void filteredQueriesFilterAndSortCorrectly() {
        LocalDate yesterday = LocalDate.of(2026, 12, 19);
        LocalDate today = LocalDate.of(2026, 12, 20);
        LocalDate tomorrow = LocalDate.of(2026, 12, 21);

        TenantTimeSlot yesterdaySlot = persistSlot(yesterday, LocalTime.of(9, 0));
        TenantTimeSlot todayEarlySlot = persistSlot(today, LocalTime.of(8, 30));
        TenantTimeSlot todayLateSlot = persistSlot(today, LocalTime.of(10, 0));
        TenantTimeSlot tomorrowSlot = persistSlot(tomorrow, LocalTime.of(9, 0));

        TenantAppointment yesterdayConfirmed = persistAppointment(yesterdaySlot, AppointmentStatus.CONFIRMED);
        TenantAppointment todayEarlyConfirmed = persistAppointment(todayEarlySlot, AppointmentStatus.CONFIRMED);
        TenantAppointment todayLateConfirmed = persistAppointment(todayLateSlot, AppointmentStatus.CONFIRMED);
        TenantAppointment todayCancelled = persistAppointment(todayLateSlot, AppointmentStatus.CANCELLED);
        TenantAppointment tomorrowCompleted = persistAppointment(tomorrowSlot, AppointmentStatus.COMPLETED);

        entityManager.flush();
        entityManager.clear();

        List<TenantAppointment> todayConfirmed =
                appointmentRepository.findByWorkDateAndStatusWithDetails(today, AppointmentStatus.CONFIRMED);
        assertThat(todayConfirmed)
                .extracting(TenantAppointment::getId)
                .containsExactly(todayLateConfirmed.getId(), todayEarlyConfirmed.getId());

        List<TenantAppointment> allToday = appointmentRepository.findByWorkDateWithDetails(today);
        assertThat(allToday).hasSize(3);
        assertThat(allToday)
                .extracting(TenantAppointment::getId)
                .containsExactlyInAnyOrder(
                        todayLateConfirmed.getId(),
                        todayCancelled.getId(),
                        todayEarlyConfirmed.getId()
                );
        assertThat(allToday.get(2).getId()).isEqualTo(todayEarlyConfirmed.getId());

        List<TenantAppointment> allConfirmed =
                appointmentRepository.findByStatusWithDetails(AppointmentStatus.CONFIRMED);
        assertThat(allConfirmed)
                .extracting(TenantAppointment::getId)
                .containsExactly(
                        todayLateConfirmed.getId(),
                        todayEarlyConfirmed.getId(),
                        yesterdayConfirmed.getId()
                );

        List<TenantAppointment> allUnfiltered = appointmentRepository.findAllWithDetails();
        assertThat(allUnfiltered).hasSize(5);
        assertThat(allUnfiltered.get(0).getId()).isEqualTo(tomorrowCompleted.getId());
        assertThat(allUnfiltered.get(4).getId()).isEqualTo(yesterdayConfirmed.getId());
    }

    @Test
    @DisplayName("Filtered workDate+status query stays constant in returned rows and bounded in latency as historical rows grow")
    void filteredQueryScalesIndependentlyOfHistoricalRowCount() {
        LocalDate today = LocalDate.of(2026, 12, 20);
        int expectedTodayConfirmed = 5;

        // Seed today's 5 CONFIRMED + 3 non-CONFIRMED appointments
        for (int i = 0; i < expectedTodayConfirmed; i++) {
            TenantTimeSlot slot = persistSlot(today, LocalTime.of(8, 0).plusMinutes(i * 15L));
            persistAppointment(slot, AppointmentStatus.CONFIRMED);
        }
        TenantTimeSlot todayOtherSlot = persistSlot(today, LocalTime.of(14, 0));
        persistAppointment(todayOtherSlot, AppointmentStatus.CANCELLED);
        persistAppointment(todayOtherSlot, AppointmentStatus.COMPLETED);
        persistAppointment(todayOtherSlot, AppointmentStatus.NO_SHOW);

        // Seed initial 100 historical appointments across 20 past days
        seedHistoricalAppointments(today.minusDays(1), 20, 5);
        entityManager.flush();
        entityManager.clear();

        // Warm up JPA/H2 statement cache
        appointmentRepository.findByWorkDateAndStatusWithDetails(today, AppointmentStatus.CONFIRMED);
        entityManager.clear();

        long startSmall = System.nanoTime();
        List<TenantAppointment> smallHistoryResult =
                appointmentRepository.findByWorkDateAndStatusWithDetails(today, AppointmentStatus.CONFIRMED);
        long smallDurationMs = (System.nanoTime() - startSmall) / 1_000_000L;

        assertThat(smallHistoryResult).hasSize(expectedTodayConfirmed);
        assertThat(smallHistoryResult)
                .allMatch(apt -> apt.getStatus() == AppointmentStatus.CONFIRMED
                        && today.equals(apt.getSlot().getWorkDate()));

        // Grow historical rows by +2,000 across 200 more past days
        seedHistoricalAppointments(today.minusDays(21), 200, 10);
        entityManager.flush();
        entityManager.clear();

        long startLarge = System.nanoTime();
        List<TenantAppointment> largeHistoryResult =
                appointmentRepository.findByWorkDateAndStatusWithDetails(today, AppointmentStatus.CONFIRMED);
        long largeDurationMs = (System.nanoTime() - startLarge) / 1_000_000L;

        // Returned row count stays strictly constant at today's confirmed count, unlike findAllWithDetails()
        assertThat(largeHistoryResult).hasSize(expectedTodayConfirmed);
        assertThat(appointmentRepository.count()).isEqualTo(expectedTodayConfirmed + 3 + 100 + 2000);
        // Filtered query remains fast (well under 500ms even in H2) and does not blow up with 20x history
        assertThat(largeDurationMs).isLessThan(Math.max(500L, smallDurationMs * 10L));
    }

    private void seedHistoricalAppointments(LocalDate startPastDate, int days, int appointmentsPerDay) {
        for (int d = 0; d < days; d++) {
            LocalDate pastDate = startPastDate.minusDays(d);
            TenantTimeSlot slot = persistSlot(pastDate, LocalTime.of(9, 0));
            for (int i = 0; i < appointmentsPerDay; i++) {
                AppointmentStatus status = (i % 2 == 0) ? AppointmentStatus.COMPLETED : AppointmentStatus.CONFIRMED;
                persistAppointment(slot, status);
            }
        }
    }
}
