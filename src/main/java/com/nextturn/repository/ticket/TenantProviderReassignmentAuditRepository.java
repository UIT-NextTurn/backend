package com.nextturn.repository.ticket;

import com.nextturn.entity.TenantProviderReassignmentAudit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * Spring Data JPA repository for {@link TenantProviderReassignmentAudit} in the tenant-isolated schema.
 */
@Repository
public interface TenantProviderReassignmentAuditRepository extends JpaRepository<TenantProviderReassignmentAudit, String> {

    List<TenantProviderReassignmentAudit> findByAppointmentIdOrderByCreatedAtAsc(String appointmentId);

    List<TenantProviderReassignmentAudit> findByTicketIdOrderByCreatedAtAsc(String ticketId);
}
