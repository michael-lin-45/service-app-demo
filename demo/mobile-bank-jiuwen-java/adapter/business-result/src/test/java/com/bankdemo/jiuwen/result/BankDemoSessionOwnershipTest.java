package com.bankdemo.jiuwen.result;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.common.middleware.redis.JedisPooledRuntimeRedisClient;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPooled;
import java.net.ServerSocket;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static com.bankdemo.jiuwen.result.BankDemoCallerVerifierTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Own real Redis/AOF and original C12/C13 components. No HTTP, native or funds authority. */
@EnabledIfSystemProperty(named="feat037.redis.executable",matches=".+")
@org.junit.jupiter.api.parallel.Execution(org.junit.jupiter.api.parallel.ExecutionMode.SAME_THREAD)
class BankDemoSessionOwnershipTest {
    @TempDir(cleanup=org.junit.jupiter.api.io.CleanupMode.NEVER) static Path serverDirectory;
    @TempDir Path directory;
    static Process server;static JedisPooled redis;static int port;
    String alice,bob;AtomicReference<List<BankDemoCallerVerifier.Credential>> catalog;
    BankDemoCallerVerifier verifier;BankDemoSessionOwnership owners;
    @BeforeAll static void start() throws Exception { startServer(serverDirectory); }
    static void startServer(Path data) throws Exception {
        try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
        server=new ProcessBuilder(System.getProperty("feat037.redis.executable"),"--bind","127.0.0.1","--port",""+port,
                "--dir",data.toString(),"--save","","--appendonly","yes","--appendfsync","always")
                .redirectErrorStream(true).redirectOutput(data.resolve("redis.log").toFile()).start();
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(true) {
            assertThat(server.isAlive()).isTrue();
            try(var probe=new Jedis("127.0.0.1",port)) {
                if("PONG".equals(probe.ping())) {
                    assertThat(probe.info("server").lines()).contains("process_id:"+server.pid());
                    assertThat(probe.configGet("appendonly")).containsEntry("appendonly","yes");
                    assertThat(probe.configGet("appendfsync")).containsEntry("appendfsync","always");break;
                }
            } catch(redis.clients.jedis.exceptions.JedisConnectionException unavailable) { if(System.nanoTime()>until)throw unavailable; }
              catch(redis.clients.jedis.exceptions.JedisDataException loading) { if(!loading.getMessage().startsWith("LOADING ") || System.nanoTime()>until)throw loading; }
            Thread.sleep(10);
        }
        redis=new JedisPooled("127.0.0.1",port);
        System.out.println("AUTH_REDIS_START pid="+server.pid()+" birth="+server.info().startInstant().orElseThrow());
    }
    @AfterAll static void stop() throws Exception { stopServer(); }
    static void stopServer() throws Exception {
        if(server==null)return;Process owned=server;
        try {
            if(owned.isAlive())try(var probe=new Jedis("127.0.0.1",port)) {
                assertThat(probe.info("server").lines()).contains("process_id:"+owned.pid());
                try { probe.shutdown(); } catch(redis.clients.jedis.exceptions.JedisConnectionException expected) { }
            }
        } finally {
            if(redis!=null){redis.close();redis=null;}
            if(!owned.waitFor(10,TimeUnit.SECONDS)){owned.destroyForcibly();owned.waitFor(5,TimeUnit.SECONDS);}
        }
        System.out.println("AUTH_REDIS_EXIT pid="+owned.pid()+" exit="+owned.exitValue());
        assertThat(owned.exitValue()).isZero();server=null;
    }
    @BeforeEach void setup() {
        alice=opaque();bob=opaque();catalog=new AtomicReference<>(List.of(credential(alice,"alice",1,true),credential(bob,"bob",1,true)));
        verifier=new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",catalog::get,CLOCK);
        owners=new BankDemoSessionOwnership(client(),verifier,CLOCK);
    }
    RuntimeRedisClient client(){return new JedisPooledRuntimeRedisClient(redis);}
    String auth(){return "Bearer "+alice;}
    String request(){return UUID.randomUUID().toString();}
    Set<String> keys(){return redis.keys("bank:demo-session-*:v1:*");}

    @Test void onlyAuthenticatedCreationEstablishesNewPermanentOwnership() {
        Set<String> before=keys();String ref=request();var created=owners.createNewSession(auth(),ref);
        assertThat(created.replayed()).isFalse();assertThat(created.sessionId()).startsWith("bank-demo-");
        owners.requireOwner(auth(),created.sessionId());assertThat(redis.ttl(owners.ownerKey(created.sessionId()))).isEqualTo(-1);
        var added=new HashSet<>(keys());added.removeAll(before);assertThat(added).hasSize(2);
        for(String key:added) { String raw=redis.get(key);assertThat(raw.contains(alice) || raw.contains(bob)).isFalse(); }
    }
    @Test void missingCredentialAndOrdinaryReadsNeverCreateOrAdoptASession() {
        Set<String> before=keys();String legacy="legacy-"+request();
        assertThatThrownBy(()->owners.createNewSession(null,request())).hasMessage("BANK_DEMO_AUTH_REQUIRED");
        assertThatThrownBy(()->owners.requireOwner(auth(),legacy)).hasMessage("BANK_DEMO_SESSION_FORBIDDEN");
        assertThat(keys()).isEqualTo(before);assertThat(redis.get(owners.ownerKey(legacy))).isNull();
    }
    @Test void repeatedCreationReturnsOriginalFactsWithoutChangingTheirBytes() {
        String ref=request();var first=owners.createNewSession(auth(),ref);String owner=redis.get(owners.ownerKey(first.sessionId()));
        var again=owners.createNewSession(auth(),ref);
        assertThat(again.sessionId()).isEqualTo(first.sessionId());assertThat(again.replayed()).isTrue();
        assertThat(redis.get(owners.ownerKey(first.sessionId()))).isEqualTo(owner);
    }
    @Test void crossCallerAndCrossSystemNeverUseAnotherOwner() {
        var first=owners.createNewSession(auth(),request());
        assertThatThrownBy(()->owners.requireOwner("Bearer "+bob,first.sessionId())).hasMessage("BANK_DEMO_SESSION_FORBIDDEN");
        var other=new BankDemoSessionOwnership(client(),new BankDemoCallerVerifier("DEMO_SIMULATION","other-bank",catalog::get,CLOCK),CLOCK);
        assertThatThrownBy(()->other.requireOwner(auth(),first.sessionId())).hasMessage("BANK_DEMO_SESSION_FORBIDDEN");
    }
    @Test void creationReplaysAlsoReauthenticateAndRotationPreservesThePrincipalOwner() {
        String ref=request();var first=owners.createNewSession(auth(),ref);String raw=redis.get(owners.ownerKey(first.sessionId()));
        String replacement=opaque();catalog.set(List.of(credential(alice,"alice",1,false),credential(replacement,"alice",2,true)));
        assertThatThrownBy(()->owners.createNewSession(auth(),ref)).hasMessage("BANK_DEMO_AUTH_REJECTED");
        owners.requireOwner("Bearer "+replacement,first.sessionId());
        assertThat(owners.createNewSession("Bearer "+replacement,ref).sessionId()).isEqualTo(first.sessionId());
        assertThat(redis.get(owners.ownerKey(first.sessionId()))).isEqualTo(raw);
    }
    @Test void twoCreatorsOfOneAuthenticatedRequestHaveOneOriginalSession() throws Exception {
        String ref=request();var pool=Executors.newFixedThreadPool(2);var barrier=new CyclicBarrier(2);
        try {
            Callable<BankDemoSessionOwnership.CreatedSession> create=()->{barrier.await(5,TimeUnit.SECONDS);return owners.createNewSession(auth(),ref);};
            var a=pool.submit(create);var b=pool.submit(create);var one=a.get(10,TimeUnit.SECONDS);var two=b.get(10,TimeUnit.SECONDS);
            assertThat(one.sessionId()).isEqualTo(two.sessionId());assertThat(one.replayed()).isNotEqualTo(two.replayed());
        } finally { pool.shutdownNow();assertThat(pool.awaitTermination(5,TimeUnit.SECONDS)).isTrue(); }
    }
    @Test void lostCreationReplyReadsTheOriginalFactsWithoutAnotherWrite() {
        var writes=new AtomicInteger();var fault=new AtomicBoolean();RuntimeRedisClient actual=client();
        RuntimeRedisClient unknown=(RuntimeRedisClient)java.lang.reflect.Proxy.newProxyInstance(RuntimeRedisClient.class.getClassLoader(),new Class<?>[]{RuntimeRedisClient.class},(proxy,method,args)->{
            Object result;try{result=method.invoke(actual,args);}catch(java.lang.reflect.InvocationTargetException failed){throw failed.getCause();}
            if(method.getName().equals("eval") && args[2] instanceof String[] values && values.length==2) {
                writes.incrementAndGet();if(fault.compareAndSet(false,true))throw new IllegalStateException("OWNED_CREATE_REPLY_LOST");
            }
            return result;
        });
        String ref=request();var creation=new BankDemoSessionOwnership(unknown,verifier,CLOCK).createNewSession(auth(),ref);
        assertThat(creation.replayed()).isTrue();assertThat(writes).hasValue(1);owners.requireOwner(auth(),creation.sessionId());
    }
    @Test void failureBeforeAWriteDoesNotGuessAnOwnerOrRetryTheWrite() {
        RuntimeRedisClient actual=client();var writes=new AtomicInteger();
        RuntimeRedisClient unavailable=(RuntimeRedisClient)java.lang.reflect.Proxy.newProxyInstance(RuntimeRedisClient.class.getClassLoader(),new Class<?>[]{RuntimeRedisClient.class},(proxy,method,args)->{
            if(method.getName().equals("eval") && args[2] instanceof String[] values && values.length==2) {writes.incrementAndGet();throw new IllegalStateException("OWNED_CREATE_BEFORE");}
            try{return method.invoke(actual,args);}catch(java.lang.reflect.InvocationTargetException failed){throw failed.getCause();}
        });
        Set<String> before=keys();String ref=request();
        assertThatThrownBy(()->new BankDemoSessionOwnership(unavailable,verifier,CLOCK).createNewSession(auth(),ref)).hasMessage("BANK_DEMO_CREATION_UNKNOWN");
        assertThat(writes).hasValue(1);assertThat(keys()).isEqualTo(before);
    }
    @Test void corruptExpiringOrDanglingOwnerFactsAreRefusedWithoutRepair() {
        for(String fault:List.of("duplicate","version","ttl","missing")) {
            String ref=request();var created=owners.createNewSession(auth(),ref);String key=owners.ownerKey(created.sessionId());String original=redis.get(key);
            if(fault.equals("duplicate"))redis.set(key,original.replace("\"version\":\"1\"","\"version\":\"1\",\"version\":\"1\""));
            else if(fault.equals("version"))redis.set(key,original.replace("\"version\":\"1\"","\"version\":\"2\""));
            else if(fault.equals("ttl"))redis.pexpire(key,300_000);
            else redis.del(key);
            String broken=redis.get(key);
            assertThatThrownBy(()->owners.requireOwner(auth(),created.sessionId())).isInstanceOf(BankDemoCallerVerifier.Failure.class);
            assertThatThrownBy(()->owners.createNewSession(auth(),ref)).isInstanceOf(BankDemoCallerVerifier.Failure.class);
            assertThat(redis.get(key)).isEqualTo(broken);
        }
    }
    @Test void unavailableStorageNeverFallsBackToPublicIdentity() {
        RuntimeRedisClient unavailable=mock(RuntimeRedisClient.class);
        when(unavailable.eval(anyString(),anyList(),any(String[].class))).thenThrow(new IllegalStateException());
        var service=new BankDemoSessionOwnership(unavailable,verifier,CLOCK);
        assertThatThrownBy(()->service.requireOwner(auth(),"public-input-required")).hasMessage("BANK_DEMO_OWNER_UNAVAILABLE");
    }
    @Test void realQueriesAndDurableDecisionReplayUseFreshAuthAndTheOriginalOwner() {
        String sid=owners.createNewSession(auth(),request()).sessionId();
        var fixture=new BankPendingTransferProjectionTest();fixture.directory=directory;
        var previous=BankPendingTransferProjectionTest.redis;BankPendingTransferProjectionTest.redis=redis;
        try {
            var capture=(BankBusinessResultCapture)new BankBusinessResultCaptureFactory("DEMO",new BankMoneyExecutionPolicy(fixture.money(),"owned-bank",true,true)).create(sid);
            var wait=fixture.waiting(sid,"task-"+request(),"call-"+request(),capture,BankPendingTransferProjectionTest.ARGS,null);
            var database=directory.resolve("core.db");fixture.save(database,wait,fixture.state(wait));
            var header=new AtomicReference<>(auth());var access=new BankDemoSessionAccess(owners,header::get);
            try(var cp=fixture.open(database)) {
                var reader=fixture.reader(cp);var view=new BankPendingTransferQueries(reader,access).read(sid).view();
                assertThat(view.sessionId()).isEqualTo(sid);
                var decision=new BankTransferDecisions.Request(view,BankTransferDecisions.Choice.CONFIRM,request(),null);
                var admitted=new BankTransferDecisions(reader,fixture.money(),"owned-bank",access).submit(decision);
                String permit=fixture.moneyRaw(wait),record=redis.get(BankTransferDecisionStore.keyFor(wait.binding()));
                var noRead=mock(com.openjiuwen.core.session.checkpointer.PersistenceCheckpointer.class);
                var moneyClient=spy(new JedisPooledRuntimeRedisClient(redis));
                var replay=new BankTransferDecisions(fixture.reader(noRead),new BankMoneyExecutionStore(moneyClient),"owned-bank",access);
                catalog.set(List.of(credential(alice,"alice",1,false),credential(bob,"bob",1,true)));
                assertThatThrownBy(()->replay.submit(decision)).hasMessage("BANK_DEMO_AUTH_REJECTED");
                header.set("Bearer "+bob);
                assertThatThrownBy(()->replay.submit(decision)).hasMessage("BANK_DEMO_SESSION_FORBIDDEN");
                verifyNoInteractions(noRead,moneyClient);
                catalog.set(List.of(credential(alice,"alice",1,true)));header.set(auth());
                var repeated=replay.submit(decision);assertThat(repeated.replayed()).isTrue();assertThat(repeated.receipt()).isEqualTo(admitted.receipt());
                verifyNoInteractions(noRead);assertThat(fixture.moneyRaw(wait)).isEqualTo(permit);
                assertThat(redis.get(BankTransferDecisionStore.keyFor(wait.binding()))).isEqualTo(record);
            }
        } finally { BankPendingTransferProjectionTest.redis=previous; }
    }
    @Test void ownedAofColdCopyPreservesTheOriginalSessionAndCreationReference() throws Exception {
        String ref=request();var original=owners.createNewSession(auth(),ref);String owner=redis.get(owners.ownerKey(original.sessionId()));
        String indexKey=owners.creationKey(verifier.verify(auth()),ref);String index=redis.get(indexKey);
        stopServer();Map<String,String> before=snapshot(serverDirectory);
        Path copy=serverDirectory.resolveSibling("owned-auth-cold-"+UUID.randomUUID());Files.createDirectory(copy);
        for(String relative:before.keySet()) {
            Path target=copy.resolve(relative);Files.createDirectories(target.getParent());Files.copy(serverDirectory.resolve(relative),target);
        }
        assertThat(snapshot(copy)).isEqualTo(before);startServer(copy);
        var restored=new BankDemoSessionOwnership(client(),new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",catalog::get,CLOCK),CLOCK);
        restored.requireOwner(auth(),original.sessionId());assertThat(restored.createNewSession(auth(),ref).sessionId()).isEqualTo(original.sessionId());
        assertThat(redis.get(restored.ownerKey(original.sessionId()))).isEqualTo(owner);assertThat(redis.get(indexKey)).isEqualTo(index);
        assertThat(redis.ttl(indexKey)).isEqualTo(-1);assertThat(snapshot(serverDirectory)).isEqualTo(before);
        String evidence=System.getProperty("p09.auth.evidence");
        if(evidence!=null) {
            Path file=Path.of(evidence);Files.createDirectories(file.getParent());
            Files.writeString(file,new ObjectMapper().writeValueAsString(Map.of("serverSession",original.sessionId(),"originalAofSha256",before,
                    "ownerSha256",digest(owner),"referenceSha256",digest(index),"originalsStable",true)),StandardOpenOption.CREATE_NEW);
        }
    }
    static Map<String,String> snapshot(Path root) throws Exception {
        var result=new TreeMap<String,String>();
        try(var paths=Files.walk(root)) {
            for(Path file:paths.filter(Files::isRegularFile).toList())
                result.put(root.relativize(file).toString(),HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))));
        }
        return result;
    }
}
