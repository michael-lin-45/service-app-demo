package com.mobileagent.app.observability;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** Private typed callback client core. No HTTP, credential issuer or protocol encoder is supplied here. */
public final class RawSourceLeaseClient implements ReasoningCapture.RawLease {
    public enum State { ACTIVE, SUBMITTED, FAILED, CANCELLED }
    /** Populated only after real authenticated lease/claim validation; constructing a record is NOT authorization. */
    public record Binding(ReasoningCapture.RawInvocation invocation,ReasoningCapture.RawProfile profile,
            String sourceProtocolVersion,String routeFingerprint,String producerArtifactSha256,Instant expiresAt) {
        public Binding {
            Objects.requireNonNull(invocation);Objects.requireNonNull(profile);Objects.requireNonNull(expiresAt);
            if(sourceProtocolVersion==null||sourceProtocolVersion.isBlank()
                    ||routeFingerprint==null||!routeFingerprint.matches("[a-f0-9]{64}")
                    ||producerArtifactSha256==null||!producerArtifactSha256.matches("[a-f0-9]{64}"))throw new IllegalArgumentException("Invalid source binding");
        }
        @Override public String toString(){return "RawSourceBinding[protocol="+sourceProtocolVersion+"]";}
    }
    /** Bounded nonblocking ownership transfer, no queue/log/storage. true means local submission, never platform acceptance. */
    public interface Upload {
        boolean delta(Binding binding,long sequence,String text);
        boolean complete(Binding binding,long sequence,ReasoningCapture.RawEndProof proof);
        void abort(Binding binding);
    }
    private final Binding binding;
    private final Set<ReasoningCapture.RawEndProof> allowedProofs;
    private final Upload upload;
    private final Clock clock;
    private final BooleanSupplier liveClaim;
    private State state=State.ACTIVE;
    private long sequence=1,sourceBytes;
    private ReasoningCapture.RawEndProof submittedProof;
    public RawSourceLeaseClient(Binding trustedBinding,ReasoningCapture.RawInvocation actualInvocation,
            ReasoningCapture.RawProfile actualProfile,String expectedProtocol,Set<ReasoningCapture.RawEndProof> allowedProofs,
            Clock clock,BooleanSupplier liveClaim,Upload upload) {
        binding=Objects.requireNonNull(trustedBinding);this.clock=Objects.requireNonNull(clock);
        this.liveClaim=Objects.requireNonNull(liveClaim);this.upload=Objects.requireNonNull(upload);
        this.allowedProofs=Set.copyOf(Objects.requireNonNull(allowedProofs));
        if(!"2".equals(expectedProtocol)||!binding.invocation().equals(actualInvocation)||!binding.profile().equals(actualProfile)
                ||!binding.sourceProtocolVersion().equals(expectedProtocol)||this.allowedProofs.isEmpty())
            throw new IllegalArgumentException("Source binding mismatch");
        if(!live())fail();
    }
    @Override public synchronized boolean text(String text) {
        if(state!=State.ACTIVE)return false;
        if(!live()||text==null||text.isEmpty())return fail();
        int bytes=0;
        for(int i=0;i<text.length();) {
            char c=text.charAt(i);int cp;
            if(Character.isHighSurrogate(c)){if(i+1==text.length()||!Character.isLowSurrogate(text.charAt(i+1)))return fail();cp=Character.toCodePoint(c,text.charAt(i+1));i+=2;}
            else if(Character.isLowSurrogate(c))return fail();else {cp=c;i++;}
            bytes+=width(cp);if(bytes>65536-sourceBytes)return fail();
        }
        for(int start=0;start<text.length();) {
            int end=start,size=0;
            while(end<text.length()){int cp=text.codePointAt(end),n=width(cp);if(size+n>4096)break;size+=n;end+=Character.charCount(cp);}
            if(!live())return fail();
            boolean submitted;try{submitted=upload.delta(binding,sequence++,text.substring(start,end));}catch(RuntimeException ignored){return fail();}
            if(!submitted||state!=State.ACTIVE)return fail();
            sourceBytes+=size;start=end;
        }
        return true;
    }
    /** Legacy caller must not bypass typed proof by invoking the old void completion. */
    @Override public synchronized void complete(){fail();}
    @Override public synchronized void complete(ReasoningCapture.RawEndProof proof) {
        if(state!=State.ACTIVE)return;
        if(proof==null||!allowedProofs.contains(proof)||!live()){fail();return;}
        boolean submitted;try{submitted=upload.complete(binding,sequence++,proof);}catch(RuntimeException ignored){fail();return;}
        if(!submitted||state!=State.ACTIVE||!live()){fail();return;}
        submittedProof=proof;state=State.SUBMITTED;
    }
    @Override public synchronized void failed(){fail();}
    @Override public synchronized void cancelled(){if(state==State.CANCELLED||state==State.FAILED)return;submittedProof=null;state=State.CANCELLED;abort();}
    private boolean live(){try{return clock.instant().isBefore(binding.expiresAt())&&liveClaim.getAsBoolean();}catch(RuntimeException ignored){return false;}}
    private boolean fail(){if(state!=State.FAILED&&state!=State.CANCELLED){submittedProof=null;state=State.FAILED;abort();}return false;}
    private void abort(){try{upload.abort(binding);}catch(RuntimeException ignored){}}
    private static int width(int cp){return cp<=127?1:cp<=2047?2:cp<=65535?3:4;}
    public synchronized State state(){return state;}
    public synchronized ReasoningCapture.RawEndProof submittedProof(){return submittedProof;}
    public synchronized long sourceBytes(){return sourceBytes;}
}
