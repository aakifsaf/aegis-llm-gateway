package com.aegis.gateway.repository;

import com.aegis.gateway.model.LlmProvider;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface LlmProviderRepository extends JpaRepository<LlmProvider, UUID> {

    List<LlmProvider> findByTenantIdAndEnabledTrue(UUID tenantId);

    List<LlmProvider> findByTenantIdIsNullAndEnabledTrue();

    Optional<LlmProvider> findByTenantIdAndNameIgnoreCase(UUID tenantId, String name);

    Optional<LlmProvider> findByTenantIdIsNullAndNameIgnoreCase(String name);
}
