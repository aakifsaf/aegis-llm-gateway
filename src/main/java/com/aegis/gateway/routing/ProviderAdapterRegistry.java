package com.aegis.gateway.routing;

import com.aegis.gateway.model.ProviderType;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Selects the matching ProviderAdapter for a given ProviderType.
 */
@Component
public class ProviderAdapterRegistry {

    private final List<ProviderAdapter> adapters;

    public ProviderAdapterRegistry(List<ProviderAdapter> adapters) {
        this.adapters = adapters;
    }

    public ProviderAdapter getAdapter(ProviderType type) {
        return adapters.stream()
                .filter(adapter -> adapter.supports(type))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("No ProviderAdapter registered for type: " + type));
    }
}
