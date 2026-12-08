package com.aegis.gateway.repository;

import com.aegis.gateway.model.Tenant;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.Optional;
import java.util.UUID;

// @Repository tells Spring this interface handles database operations
@Repository
public interface TenantRepository extends JpaRepository<Tenant, UUID> {
    
    // Spring Data JPA is "magic" - just by naming this method 'findByApiKeyHash', 
    // Spring will automatically write the SQL query: SELECT * FROM tenant WHERE api_key_hash = ?
    Optional<Tenant> findByApiKeyHash(String apiKeyHash);
}
