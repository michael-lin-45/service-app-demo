package com.mobileagent.app.observability;
import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;
import java.time.Duration;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
class RawMetadataDispatchBoundaryTest {
    static class GateTimer extends RawMetadataHttpClientTest.ManualTimer {
        int number; final int trigger; final boolean fire;
        GateTimer(RawMetadataHttpClientTest.ClockState c,int trigger,boolean fire){super(c);this.trigger=trigger;this.fire=fire;}
        @Override public ScheduledFuture<?> schedule(Runnable r,long d,TimeUnit unit){
            Task task=(Task)super.schedule(r,d,unit);
            if(++number==trigger){clock.nanos+=unit.toNanos(d);if(fire)task.run();}
            return task;
        }
    }
    static boolean committed(RawMetadataHttpClient.Receipt r)throws Exception {
        try{return (Boolean)r.getClass().getMethod("dispatchCommitted").invoke(r);}
        catch(NoSuchMethodException oldVersion){return false;}
    }
    @Test void timerWinningBeforeLeaseCommitDoesNotInvokeExchange()throws Exception{
        var f=new RawMetadataHttpClientTest.Fixture();var timer=new GateTimer(f.clock,2,true);
        var client=new RawMetadataHttpClient(RawMetadataHttpClientTest.ORIGIN,c->f.material(),f.exchange,timer,()->f.clock.nanos,f.limits,f.receipts::add);
        var h=(RawMetadataHttpClient.Handle)client.start(RawMetadataHttpClientTest.CONTEXT,f.budget(),f.receiver);
        assertEquals(0,f.exchange.calls.size(),"timer terminated handle before dispatch commit");assertFalse(committed(h.receipt()));assertEquals("PHASE_NOT_DISPATCHED",h.receipt().outcome().name());assertEquals(RawMetadataHttpClient.Remote.NOT_CONTACTED,h.receipt().remote());assertEquals(1,f.receiver.failed);
    }
    @Test void timerWinningBeforeClaimCommitDoesNotRepostClaim()throws Exception{
        var f=new RawMetadataHttpClientTest.Fixture();var timer=new GateTimer(f.clock,4,true);
        var client=new RawMetadataHttpClient(RawMetadataHttpClientTest.ORIGIN,c->f.material(),f.exchange,timer,()->f.clock.nanos,f.limits,f.receipts::add);
        var h=(RawMetadataHttpClient.Handle)client.start(RawMetadataHttpClientTest.CONTEXT,f.budget(),f.receiver);
        f.exchange.calls.get(0).answer(RawMetadataHttpClientTest.lease());
        assertEquals(1,f.exchange.calls.size(),"only original lease; timer won before claim dispatch commit");assertFalse(committed(h.receipt()));assertEquals("PHASE_NOT_DISPATCHED",h.receipt().outcome().name());assertEquals(RawMetadataHttpClient.Remote.LEASE_ACK_NOT_CLEANED,h.receipt().remote());assertEquals(0,f.receiver.ready);
    }
    @Test void expiredSharedBudgetBeforeCommitRejectsEvenIfTimerHasNotRun()throws Exception{
        var f=new RawMetadataHttpClientTest.Fixture();var timer=new GateTimer(f.clock,2,false);
        var client=new RawMetadataHttpClient(RawMetadataHttpClientTest.ORIGIN,c->f.material(),f.exchange,timer,()->f.clock.nanos,f.limits,f.receipts::add);
        var h=(RawMetadataHttpClient.Handle)client.start(RawMetadataHttpClientTest.CONTEXT,f.budget(),f.receiver);
        assertEquals(0,f.exchange.calls.size());assertFalse(committed(h.receipt()));assertEquals("PHASE_NOT_DISPATCHED",h.receipt().outcome().name());
    }
    @Test void stopAfterCommitIsInflightUnknownAndDoesNotWaitOnExchange()throws Exception{
        var f=new RawMetadataHttpClientTest.Fixture();var h=f.start();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var error=new AtomicReference<Throwable>();
        f.exchange.claimGate=()->{entered.countDown();try{if(!release.await(2,TimeUnit.SECONDS))throw new AssertionError("controlled exchange gate");}catch(InterruptedException e){throw new AssertionError(e);}};
        var worker=new Thread(()->{try{f.exchange.calls.get(0).answer(RawMetadataHttpClientTest.lease());}catch(Throwable e){error.set(e);}},"p01-dispatch-committed");worker.setDaemon(true);worker.start();assertTrue(entered.await(1,TimeUnit.SECONDS));
        var closer=new Thread(h::close,"p01-stop-after-commit");closer.setDaemon(true);closer.start();closer.join(1000);boolean closed=!closer.isAlive();assertFalse(h.receipt().ownedBytesClearedAndCancelRequested(),"committed future not returned/bound yet");long pendingRevision=h.receipt().revision();release.countDown();worker.join(1000);
        assertTrue(closed);assertFalse(worker.isAlive());assertNull(error.get());assertEquals(2,f.exchange.calls.size());assertTrue(committed(h.receipt()));assertEquals(RawMetadataHttpClient.Remote.UNKNOWN,h.receipt().remote());assertTrue(f.exchange.calls.get(1).future.isCancelled());assertTrue(h.receipt().ownedBytesClearedAndCancelRequested());assertTrue(h.receipt().revision()>pendingRevision);assertEquals(0,f.receiver.ready);
    }
}
