package com.mobileagent.app.observability;

import java.time.Clock;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Explicit optional producer seam. No default bean, HTTP transport or source-credential issuer. */
public final class RawSourceProducerFactory implements ReasoningCapture.RawFactory {
    @FunctionalInterface public interface GrantLookup {
        /** Bounded nonblocking lookup of a previously authenticated exact grant. Never perform network IO here. */
        ApprovedGrant find(ReasoningCapture.RawInvocation actualInvocation,ReasoningCapture.RawProfile actualProfile);
    }
    /** Data construction alone is not approval. A trusted issuer/lookup is still required outside this component. */
    public static final class ApprovedGrant {
        private final RawSourceLeaseClient.Binding binding;
        private final Set<ReasoningCapture.RawEndProof> allowedProofs;
        private final BooleanSupplier live;
        private final RawSourceLeaseClient.Upload upload;
        private final AtomicBoolean consumed=new AtomicBoolean();
        public ApprovedGrant(RawSourceLeaseClient.Binding binding,Set<ReasoningCapture.RawEndProof> allowedProofs,BooleanSupplier live,RawSourceLeaseClient.Upload upload){
            this.binding=Objects.requireNonNull(binding);this.allowedProofs=Set.copyOf(Objects.requireNonNull(allowedProofs));
            this.live=Objects.requireNonNull(live);this.upload=Objects.requireNonNull(upload);
        }
        @Override public String toString(){return "ApprovedRawSourceGrant[REDACTED]";}
    }
    private final GrantLookup lookup;
    private final Clock clock;
    public RawSourceProducerFactory(Clock clock,GrantLookup lookup){this.clock=Objects.requireNonNull(clock);this.lookup=Objects.requireNonNull(lookup);}
    /** Optional setup is selected from the same lookup object; no independent preparer bean or default budget. */
    public ReasoningCapture.RawPreparation preparation(){return lookup instanceof ReasoningCapture.RawPreparation p?p:null;}
    @Override public ReasoningCapture.RawLease claim(ReasoningCapture.RawInvocation invocation,ReasoningCapture.RawProfile profile){
        try{
            if(invocation==null||profile==null)return null;
            ApprovedGrant grant=lookup.find(invocation,profile);
            if(grant==null||!"2".equals(grant.binding.sourceProtocolVersion())||grant.allowedProofs.isEmpty()
                    ||!grant.binding.invocation().equals(invocation)||!grant.binding.profile().equals(profile)
                    ||!clock.instant().isBefore(grant.binding.expiresAt())||!grant.live.getAsBoolean()
                    ||!grant.consumed.compareAndSet(false,true))return null;
            var client=new RawSourceLeaseClient(grant.binding,invocation,profile,"2",grant.allowedProofs,clock,grant.live,grant.upload);
            return client.state()==RawSourceLeaseClient.State.ACTIVE?client:null;
        }catch(RuntimeException ignored){return null;}
    }
}
