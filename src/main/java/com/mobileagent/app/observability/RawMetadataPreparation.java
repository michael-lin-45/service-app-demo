package com.mobileagent.app.observability;

import java.time.*;import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;import java.util.function.*;

/** Private RAW-only metadata setup. No default bean/transport or unapproved text buffer. One approved slot per instance. */
public final class RawMetadataPreparation implements ReasoningCapture.RawPreparation,RawSourceProducerFactory.GrantLookup {
    public record Context(ReasoningCapture.RawInvocation invocation,ReasoningCapture.RawProfile profile){ }
    public record Budget(Clock clock,Instant approvalDeadline,Instant callStartDeadline,Duration configuredSetupCap){
        public Budget{Objects.requireNonNull(clock);Objects.requireNonNull(approvalDeadline);Objects.requireNonNull(callStartDeadline);if(configuredSetupCap==null||configuredSetupCap.isNegative()||configuredSetupCap.isZero())throw new IllegalArgumentException("Missing candidate setup budget");}
        Instant deadline(){Instant d=clock.instant().plus(configuredSetupCap);if(approvalDeadline.isBefore(d))d=approvalDeadline;if(callStartDeadline.isBefore(d))d=callStartDeadline;return d;}
    }
    public static final class OwnedGrant {
        final Object ownerFence,key;final Context context;final RawSourceProducerFactory.ApprovedGrant grant;
        private OwnedGrant(Object fence,Object key,Context c,RawSourceProducerFactory.ApprovedGrant g){ownerFence=fence;this.key=key;context=Objects.requireNonNull(c);grant=Objects.requireNonNull(g);}
    }
    public interface RequestHandle {void close();void invalidateOwnedClaim();}
    public final class OwnerScope {
        private final Object fence=new Object(),key=new Object();private RawSourceProducerFactory.ApprovedGrant registered;
        private OwnerScope(){}
        public synchronized OwnedGrant grant(Context c,RawSourceProducerFactory.ApprovedGrant g){if(registered!=null&&registered!=g)throw new IllegalStateException("One grant per request");registered=g;return new OwnedGrant(fence,key,c,g);}
    }
    public interface Receiver{OwnerScope ownerScope();void ready(OwnedGrant grant);void failed();}
    public interface MetadataClient{
        /** Handle is tied to this actual request before body decoding, never chosen by response fields. */
        RequestHandle start(Context context,Budget budget,Receiver receiver);
    }
    private final MetadataClient client;private final Function<Context,Budget> budgetProvider;
    private final AtomicReference<Session> onlyAttempt=new AtomicReference<>();
    public RawMetadataPreparation(MetadataClient client,Function<Context,Budget> budgetProvider){this.client=Objects.requireNonNull(client);this.budgetProvider=Objects.requireNonNull(budgetProvider);}
    @Override public ReasoningCapture.RawSetup begin(ReasoningCapture.RawInvocation invocation,ReasoningCapture.RawProfile profile){
        Context context=new Context(invocation,profile);Session s=new Session(context,budgetProvider.apply(context));
        if(!onlyAttempt.compareAndSet(null,s)){s.unavailable();return s;}
        if(s.remaining().isZero()){s.unavailable();return s;}
        try{s.attach(client.start(context,s.budget,s));}catch(RuntimeException ignored){s.unavailable();}
        return s;
    }
    @Override public RawSourceProducerFactory.ApprovedGrant find(ReasoningCapture.RawInvocation invocation,ReasoningCapture.RawProfile profile){
        Session s=onlyAttempt.get();if(s==null)return null;return s.find(new Context(invocation,profile));
    }
    final class Session implements ReasoningCapture.RawSetup,Receiver {
        final Context context;final Budget budget;final Instant deadline;final long monotonicEnd;
        final CompletableFuture<Boolean> signal=new CompletableFuture<>();RequestHandle http;boolean ioClosed,userCancelled,invalidateWanted,invalidateSent;int phase;OwnedGrant armed;Object transferredKey;final OwnerScope scope=new OwnerScope();
        // 0 waiting,1 armed,2 ordinary,3 transferred,4 user cancelled
        Session(Context c,Budget b){context=c;budget=Objects.requireNonNull(b);deadline=b.deadline();long n=b.configuredSetupCap().toNanos();monotonicEnd=System.nanoTime()+n;}
        @Override public Duration remaining(){try{long wall=Duration.between(budget.clock().instant(),deadline).toNanos();long nanos=Math.min(wall,monotonicEnd-System.nanoTime());return nanos<=0?Duration.ZERO:Duration.ofNanos(nanos);}catch(RuntimeException invalidClock){return Duration.ZERO;}}
        @Override public CompletableFuture<Boolean> signal(){return signal;}
        @Override public OwnerScope ownerScope(){return scope;}
        private boolean ours(OwnedGrant g){return g!=null&&g.ownerFence==scope.fence&&context.equals(g.context);}
        void attach(RequestHandle handle){boolean close,invalidate;synchronized(this){http=handle;close=ioClosed;invalidate=invalidateWanted&&!invalidateSent&&handle!=null;if(invalidate)invalidateSent=true;}if(close)close(handle);if(invalidate)invalidate(handle);}
        private void closeHttp(){RequestHandle h;synchronized(this){if(ioClosed)return;ioClosed=true;h=http;}close(h);}
        private void close(RequestHandle h){if(h!=null)try{h.close();}catch(RuntimeException ignored){}}
        private void invalidate(RequestHandle h){if(h!=null)try{h.invalidateOwnedClaim();}catch(RuntimeException ignored){}}
        private void invalidateOwn(){RequestHandle h;synchronized(this){invalidateWanted=true;h=http;if(h==null||invalidateSent)return;invalidateSent=true;}invalidate(h);}
        @Override public void ready(OwnedGrant value){boolean accepted=false,dispose=false;synchronized(this){if(value!=null&&((phase==1&&armed!=null&&value.key==armed.key)||(phase==3&&value.key==transferredKey))&&ours(value))return;if(!ours(value)){if(phase==0)phase=2;}else if(phase==3){/* one request cannot issue another grant; preserve transferred owner */}else if(phase!=0){dispose=true;}else if(remaining().isZero()){phase=2;dispose=true;}else{armed=value;phase=1;accepted=true;}}closeHttp();if(dispose)invalidateOwn();signal.complete(accepted);}
        @Override public void failed(){unavailable();}
        @Override public void unavailable(){OwnedGrant drop;synchronized(this){if(phase==3||phase==4)return;drop=armed;armed=null;phase=2;}closeHttp();if(ours(drop))invalidateOwn();signal.complete(false);}
        @Override public void userCancelled(){OwnedGrant drop;synchronized(this){if(phase==3)return;userCancelled=true;drop=armed;armed=null;phase=4;}closeHttp();if(ours(drop))invalidateOwn();/* do not emit a normal result reentrantly during downstream cancel */}
        @Override public synchronized boolean isUserCancelled(){return userCancelled;}
        synchronized RawSourceProducerFactory.ApprovedGrant find(Context actual){return phase==1&&!remaining().isZero()&&context.equals(actual)&&armed!=null?armed.grant:null;}
        @Override public void handoff(boolean accepted){OwnedGrant drop=null;synchronized(this){if(phase==4)return;if(accepted&&phase==1){phase=3;transferredKey=armed.key;armed=null;}else{drop=armed;armed=null;phase=2;}}closeHttp();if(ours(drop))invalidateOwn();}
    }
}
