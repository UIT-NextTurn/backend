package com.nextturn.entity;

import com.nextturn.enums.ProviderAssignmentMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Immutable audit trail entry recording consensual Service Point (Specialist) reassignments
 * performed before check-in (on a {@link TenantAppointment}), during check-in, or after check-in
 * (on a {@link TenantQueueTicket}).
 */
@Entity
@Table(
        name = "tenant__provider_reassignment_audits",
        indexes = {
                @Index(name = "idx_tenant__reassign_audit_apt_time", columnList = "appointment_id, created_at"),
                @Index(name = "idx_tenant__reassign_audit_tkt_time", columnList = "ticket_id, created_at")
        }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class TenantProviderReassignmentAudit {

    @Id
    @Column(name = "id", length = 36, nullable = false, updatable = false)
    private String id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "appointment_id")
    private TenantAppointment appointment;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "ticket_id")
    private TenantQueueTicket ticket;

    @Column(name = "actor_id", length = 100, nullable = false)
    private String actorId;

    @Column(name = "previous_provider_id", length = 36)
    private String previousProviderId;

    @Column(name = "new_provider_id", length = 36)
    private String newProviderId;

    @Enumerated(EnumType.STRING)
    @Column(name = "assignment_mode", length = 20, nullable = false)
    private ProviderAssignmentMode assignmentMode;

    @Column(name = "reason", length = 500)
    private String reason;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}
