package com.mobileagent.app.orchestration;

import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * C2 fix: Resolves clarify-peer domains from yml config at startup.
 *
 * <p>Replaces 3 hardcoded "CLARIFY".equals(domain) checks in Java with
 * a config-driven lookup. Adding a new clarify-peer intent only requires
 * setting {@code clarify-peer: true} in application.yml — no Java changes.
 *
 * <p>Pattern mirrors DomainOutputKeyResolver: read config once at
 * construction, cache as immutable set, expose boolean check.
 */
@Slf4j
@Component
public class ClarifyPeerDomainResolver {

    private final Set<String> clarifyPeerDomains;

    public ClarifyPeerDomainResolver(SubGraphProperties routingProps) {
        this.clarifyPeerDomains = routingProps.getIntents().stream()
            .filter(SubGraphConfigProps::isClarifyPeer)
            .map(SubGraphConfigProps::getDomain)
            .filter(d -> d != null && !d.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
        log.info("[ClarifyPeerDomainResolver] Clarify-peer domains: {}", clarifyPeerDomains);
    }

    /**
     * Check if a domain is a clarify-peer domain.
     * @param domain the domain name from a step (e.g., "CLARIFY")
     * @return true if any intent with this domain has clarify-peer=true in yml
     */
    public boolean isClarifyPeer(String domain) {
        return domain != null && clarifyPeerDomains.contains(domain);
    }
}
