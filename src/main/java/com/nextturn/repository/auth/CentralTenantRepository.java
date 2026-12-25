package com.nextturn.repository.auth;

import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;

/**
 * Spring Data JPA repository for {@link CentralTenant} management in the master schema.
 */
@Repository
public interface CentralTenantRepository extends JpaRepository<CentralTenant, String> {

    /**
     * Finds an active, non-deleted tenant by case-insensitive tenant code.
     *
     * @param tenantCode the unique alphanumeric tenant code (e.g. "clinic_sai_gon")
     * @return an Optional containing the matched {@link CentralTenant}, or empty if not found
     */
    Optional<CentralTenant> findByTenantCodeIgnoreCaseAndIsDeletedFalse(String tenantCode);

    Optional<CentralTenant> findByTenantCodeAndIsDeletedFalse(String tenantCode);

    Optional<CentralTenant> findByAdminEmailIgnoreCaseAndIsDeletedFalse(String adminEmail);

    /**
     * Checks if a tenant exists with the given code and is not soft-deleted.
     *
     * @param tenantCode the tenant code to check
     * @return {@code true} if the tenant exists, {@code false} otherwise
     */
    boolean existsByTenantCodeIgnoreCaseAndIsDeletedFalse(String tenantCode);

    Optional<CentralTenant> findByIdpEmailDomainIgnoreCaseAndIsDeletedFalse(String idpEmailDomain);

    boolean existsByIdpEmailDomainIgnoreCaseAndTenantCodeNotAndIsDeletedFalse(String idpEmailDomain, String tenantCode);

    /**
     * Finds an active, non-deleted tenant by public widget API key (REQ-AUTH-06).
     *
     * @param widgetApiKey public widget integration key
     * @return an Optional containing the matched {@link CentralTenant}, or empty if not found
     */
    Optional<CentralTenant> findByWidgetApiKeyAndIsDeletedFalse(String widgetApiKey);

    /**
     * Multi-criteria tenant search and filtering with pagination (REQ-TNT-04).
     *
     * @param keyword  optional search term matching tenantName, tenantCode, or adminEmail
     * @param status   optional filter by lifecycle status
     * @param pageable pagination parameters
     * @return paged collection of matching central tenants
     */
    @Query("""
        SELECT t FROM CentralTenant t
        WHERE t.isDeleted = false
          AND (:status IS NULL OR t.status = :status)
          AND (
              :keyword IS NULL OR :keyword = ''
              OR LOWER(t.tenantName) LIKE LOWER(CONCAT('%', :keyword, '%'))
              OR LOWER(t.tenantCode) LIKE LOWER(CONCAT('%', :keyword, '%'))
              OR LOWER(t.adminEmail) LIKE LOWER(CONCAT('%', :keyword, '%'))
          )
    """)
    Page<CentralTenant> searchTenants(
            @Param("keyword") String keyword,
            @Param("status") TenantStatus status,
            Pageable pageable
    );
}
