package com.nextturn.enums;

/**
 * Mode of consensual Service Point (Specialist) reassignment on an Appointment or Queue Ticket.
 */
public enum ProviderAssignmentMode {
    /**
     * Assigned to a specific eligible alternative Service Point ({@code providerId != null}).
     */
    SPECIFIC,

    /**
     * Cleared from a locked Service Point and returned to pooled least-loaded auto-routing.
     */
    AUTO_ROUTE
}
