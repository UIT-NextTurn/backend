package com.nextturn.service.tenant.impl;

import com.nextturn.dto.tenant.AddWidgetAllowedDomainRequest;
import com.nextturn.dto.tenant.PublicWidgetConfigResponse;
import com.nextturn.dto.tenant.RotateWidgetSecretResponse;
import com.nextturn.dto.tenant.TenantWidgetConfigResponse;
import com.nextturn.dto.tenant.WidgetAllowedDomainResponse;
import com.nextturn.entity.CentralAllowedDomain;
import com.nextturn.entity.CentralTenant;
import com.nextturn.enums.TenantStatus;
import com.nextturn.exception.tenant.TenantErrorCode;
import com.nextturn.exception.tenant.TenantException;
import com.nextturn.infrastructure.logging.LogContract;
import com.nextturn.infrastructure.logging.LogDomain;
import com.nextturn.infrastructure.logging.LogOutcome;
import com.nextturn.repository.auth.CentralAllowedDomainRepository;
import com.nextturn.repository.auth.CentralTenantRepository;
import com.nextturn.service.BaseService;
import com.nextturn.service.tenant.TenantCacheService;
import com.nextturn.service.tenant.TenantWidgetConfigService;
import com.nextturn.util.WidgetOriginUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Default implementation of {@link TenantWidgetConfigService} operating against
 * {@code nextturn_master.central__tenants} and {@code nextturn_master.central__allowed_domains}.
 */
@Service
public class TenantWidgetConfigServiceImpl extends BaseService implements TenantWidgetConfigService {

    private static final Logger log = LoggerFactory.getLogger(TenantWidgetConfigServiceImpl.class);

    private final CentralTenantRepository centralTenantRepository;
    private final CentralAllowedDomainRepository allowedDomainRepository;
    private final TenantCacheService tenantCacheService;

    @Autowired
    public TenantWidgetConfigServiceImpl(
            CentralTenantRepository centralTenantRepository,
            CentralAllowedDomainRepository allowedDomainRepository,
            @Autowired(required = false) TenantCacheService tenantCacheService,
            @Autowired(required = false) TransactionTemplate transactionTemplate
    ) {
        super(transactionTemplate);
        this.centralTenantRepository = centralTenantRepository;
        this.allowedDomainRepository = allowedDomainRepository;
        this.tenantCacheService = tenantCacheService;
    }

    @Override
    public PublicWidgetConfigResponse getPublicWidgetConfig(String tenantCode) {
        if (tenantCode == null || tenantCode.isBlank()) {
            throw new TenantException(TenantErrorCode.TENANT_NOT_FOUND);
        }
        CentralTenant tenant = centralTenantRepository
                .findByTenantCodeIgnoreCaseAndIsDeletedFalse(tenantCode.trim())
                .orElseThrow(() -> new TenantException(TenantErrorCode.TENANT_NOT_FOUND));

        if (tenant.getStatus() != TenantStatus.ACTIVE) {
            throw new TenantException(TenantErrorCode.TENANT_SUSPENDED);
        }

        List<CentralAllowedDomain> domains = allowedDomainRepository.findByTenantIdOrderByCreatedAtAsc(tenant.getId());
        List<String> allowedOrigins = toNormalizedOrigins(domains);
        boolean hasApiKey = tenant.getWidgetApiKey() != null && !tenant.getWidgetApiKey().isBlank();
        boolean hasSecret = tenant.getWidgetSecretKey() != null && !tenant.getWidgetSecretKey().isBlank();

        return PublicWidgetConfigResponse.builder()
                .tenantCode(tenant.getTenantCode())
                .tenantName(tenant.getTenantName())
                .configured(hasApiKey && hasSecret && !allowedOrigins.isEmpty())
                .widgetApiKey(hasApiKey ? tenant.getWidgetApiKey() : null)
                .hasSecret(hasSecret)
                .allowedOrigins(allowedOrigins)
                .build();
    }

    @Override
    public TenantWidgetConfigResponse getTenantWidgetConfig(String tenantIdOrCode) {
        CentralTenant tenant = resolveTenant(tenantIdOrCode);
        return buildAdminResponse(tenant);
    }

    @Override
    public TenantWidgetConfigResponse addAllowedDomain(
            String tenantIdOrCode,
            AddWidgetAllowedDomainRequest request
    ) {
        if (request == null || request.getDomainName() == null || request.getDomainName().isBlank()) {
            throw new TenantException(TenantErrorCode.INVALID_WIDGET_ORIGIN);
        }

        String normalizedOrigin = WidgetOriginUtil.normalizeStrictOrigin(request.getDomainName());
        if (normalizedOrigin == null) {
            throw new TenantException(TenantErrorCode.INVALID_WIDGET_ORIGIN);
        }

        CentralTenant tenant = executeInTransaction(status -> {
            CentralTenant resolved = resolveTenant(tenantIdOrCode);

            List<CentralAllowedDomain> existing = allowedDomainRepository.findByTenantIdOrderByCreatedAtAsc(resolved.getId());
            boolean duplicate = existing.stream().anyMatch(entry -> {
                String entryOrigin = WidgetOriginUtil.toCspOrigin(entry.getDomainName());
                return normalizedOrigin.equalsIgnoreCase(entry.getDomainName())
                        || normalizedOrigin.equalsIgnoreCase(entryOrigin);
            });
            if (duplicate) {
                throw new TenantException(TenantErrorCode.WIDGET_DOMAIN_ALREADY_EXISTS);
            }

            CentralAllowedDomain entity = CentralAllowedDomain.builder()
                    .id(UUID.randomUUID().toString())
                    .tenantId(resolved.getId())
                    .domainName(normalizedOrigin)
                    .build();
            allowedDomainRepository.save(entity);
            return resolved;
        });

        LogContract.info(log, LogDomain.TENANT, "widget_domain_added")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenant.getTenantCode())
                .field("origin", normalizedOrigin)
                .emit();

        return buildAdminResponse(tenant);
    }

    @Override
    public TenantWidgetConfigResponse removeAllowedDomain(String tenantIdOrCode, String domainId) {
        if (domainId == null || domainId.isBlank()) {
            throw new TenantException(TenantErrorCode.WIDGET_DOMAIN_NOT_FOUND);
        }

        CentralTenant tenant = executeInTransaction(status -> {
            CentralTenant resolved = resolveTenant(tenantIdOrCode);
            CentralAllowedDomain existing = allowedDomainRepository
                    .findByIdAndTenantId(domainId.trim(), resolved.getId())
                    .orElseThrow(() -> new TenantException(TenantErrorCode.WIDGET_DOMAIN_NOT_FOUND));
            allowedDomainRepository.delete(existing);
            return resolved;
        });

        LogContract.info(log, LogDomain.TENANT, "widget_domain_removed")
                .outcome(LogOutcome.SUCCESS)
                .tenant(tenant.getTenantCode())
                .entity("domain", domainId.trim())
                .emit();

        return buildAdminResponse(tenant);
    }

    @Override
    public RotateWidgetSecretResponse rotateWidgetSecret(String tenantIdOrCode) {
        CentralTenant updated = executeInTransaction(status -> {
            CentralTenant resolved = resolveTenant(tenantIdOrCode);
            if (resolved.getWidgetApiKey() == null || resolved.getWidgetApiKey().isBlank()) {
                resolved.setWidgetApiKey("nt_pub_" + UUID.randomUUID().toString().replace("-", ""));
            }
            resolved.setWidgetSecretKey("nt_sec_" + UUID.randomUUID().toString().replace("-", ""));
            return centralTenantRepository.save(resolved);
        });

        if (tenantCacheService != null) {
            try {
                tenantCacheService.evictTenantConfigCache(updated.getId(), updated.getTenantCode());
            } catch (Exception ex) {
                LogContract.warn(log, LogDomain.TENANT, "widget_secret_cache_evict")
                        .outcome(LogOutcome.DEGRADED)
                        .tenant(updated.getTenantCode())
                        .cause(ex)
                        .emit();
            }
        }

        LogContract.info(log, LogDomain.SECURITY, "widget_secret_rotated")
                .outcome(LogOutcome.SUCCESS)
                .tenant(updated.getTenantCode())
                .emit();

        return RotateWidgetSecretResponse.builder()
                .tenantId(updated.getId())
                .tenantCode(updated.getTenantCode())
                .widgetApiKey(updated.getWidgetApiKey())
                .widgetSecretKey(updated.getWidgetSecretKey())
                .build();
    }

    private CentralTenant resolveTenant(String tenantIdOrCode) {
        if (tenantIdOrCode == null || tenantIdOrCode.isBlank()) {
            throw new TenantException(TenantErrorCode.TENANT_NOT_FOUND);
        }
        String trimmed = tenantIdOrCode.trim();
        return centralTenantRepository.findById(trimmed)
                .filter(t -> !Boolean.TRUE.equals(t.getIsDeleted()))
                .or(() -> centralTenantRepository.findByTenantCodeIgnoreCaseAndIsDeletedFalse(trimmed))
                .orElseThrow(() -> new TenantException(TenantErrorCode.TENANT_NOT_FOUND));
    }

    private TenantWidgetConfigResponse buildAdminResponse(CentralTenant tenant) {
        List<CentralAllowedDomain> domains = allowedDomainRepository.findByTenantIdOrderByCreatedAtAsc(tenant.getId());
        List<String> allowedOrigins = toNormalizedOrigins(domains);
        List<WidgetAllowedDomainResponse> domainResponses = domains.stream()
                .map(WidgetAllowedDomainResponse::fromEntity)
                .toList();

        boolean hasApiKey = tenant.getWidgetApiKey() != null && !tenant.getWidgetApiKey().isBlank();
        boolean hasSecret = tenant.getWidgetSecretKey() != null && !tenant.getWidgetSecretKey().isBlank();

        return TenantWidgetConfigResponse.builder()
                .tenantId(tenant.getId())
                .tenantCode(tenant.getTenantCode())
                .tenantName(tenant.getTenantName())
                .configured(tenant.getStatus() == TenantStatus.ACTIVE && hasApiKey && hasSecret && !allowedOrigins.isEmpty())
                .widgetApiKey(hasApiKey ? tenant.getWidgetApiKey() : null)
                .hasSecret(hasSecret)
                .allowedOrigins(allowedOrigins)
                .domains(domainResponses)
                .build();
    }

    private List<String> toNormalizedOrigins(List<CentralAllowedDomain> domains) {
        if (domains == null || domains.isEmpty()) {
            return List.of();
        }
        Set<String> uniqueOrigins = new LinkedHashSet<>();
        for (CentralAllowedDomain domain : domains) {
            if (domain == null) {
                continue;
            }
            String origin = WidgetOriginUtil.toCspOrigin(domain.getDomainName());
            if (origin != null) {
                uniqueOrigins.add(origin);
            }
        }
        return List.copyOf(uniqueOrigins);
    }
}
