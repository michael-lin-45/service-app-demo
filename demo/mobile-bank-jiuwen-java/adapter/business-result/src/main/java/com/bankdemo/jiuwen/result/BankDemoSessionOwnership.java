package com.bankdemo.jiuwen.result;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.*;
import static com.bankdemo.jiuwen.result.BankDemoCallerVerifier.Kind.*;
import static com.bankdemo.jiuwen.result.BankDemoCallerVerifier.failure;

/** Independent permanent admission facts. Never repairs or adopts an existing bank session. */
public final class BankDemoSessionOwnership {
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_LONG_FOR_INTS)
            .enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private static final String READ="local v=redis.call('GET',KEYS[1]); return {v or false,redis.call('TTL',KEYS[1])}";
    private static final String CREATE="""
        local old=redis.call('GET',KEYS[1])
        if old then
          if redis.call('TTL',KEYS[1])~=-1 then return {-1,''} end
          return {2,old}
        end
        if redis.call('EXISTS',KEYS[2])~=0 then return {-2,''} end
        redis.call('MSET',KEYS[1],ARGV[1],KEYS[2],ARGV[2]); return {1,ARGV[1]}
        """;
    private static final Set<String> REF_FIELDS=Set.of("version","system","issuer","subject","request","session");
    private static final Set<String> OWNER_FIELDS=Set.of("version","system","issuer","subject","request","session","createdAtEpochMilli");
    public record CreatedSession(String sessionId, boolean replayed) { }
    private final RuntimeRedisClient redis;
    private final BankDemoCallerVerifier verifier;
    private final Clock clock;

    public BankDemoSessionOwnership(RuntimeRedisClient redis,BankDemoCallerVerifier verifier,Clock clock) {
        this.redis=Objects.requireNonNull(redis);this.verifier=Objects.requireNonNull(verifier);this.clock=Objects.requireNonNull(clock);
    }

    /** Only this authenticated creation boundary generates session IDs and establishes ownership. */
    public CreatedSession createNewSession(String actualAuthorization,String creationRequest) {
        var caller=verifier.verify(actualAuthorization);requireId(creationRequest);
        String sid="bank-demo-"+UUID.randomUUID();String reference=creationKey(caller,creationRequest);
        var fields=identity(caller,creationRequest,sid);String ref=encode(fields);
        var owner=new LinkedHashMap<String,Object>(fields);long created;
        try { created=clock.millis(); }
        catch(RuntimeException unavailable) { throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNAVAILABLE"); }
        if(created<1)throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNAVAILABLE");
        owner.put("createdAtEpochMilli",created);String ownerRaw=encode(owner);Object result;
        try { result=redis.eval(CREATE,List.of(reference,ownerKey(sid)),ref,ownerRaw); }
        catch(RuntimeException unknown) {
            // An unknown reply never causes a second write. Read the original caller/request fact.
            String stored=read(reference);
            if(stored==null)throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNKNOWN");
            return resolve(caller,creationRequest,reference,stored,true);
        }
        if(!(result instanceof List<?> reply) || reply.size()!=2 || !(reply.get(0) instanceof Long code) || (code!=1 && code!=2))
            throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNCERTAIN");
        String raw=wireText(reply.get(1));
        if(code==1 && !ref.equals(raw))throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNCERTAIN");
        return resolve(caller,creationRequest,reference,raw,code==2);
    }

    /** Reauthenticates on every call, including a business decision replay. This method never writes. */
    public void requireOwner(String actualAuthorization,String sessionId) {
        var caller=verifier.verify(actualAuthorization);
        if(!BankDemoCallerVerifier.validId(sessionId))throw failure(FORBIDDEN,"BANK_DEMO_SESSION_FORBIDDEN");
        String raw=read(ownerKey(sessionId));
        if(raw==null)throw failure(FORBIDDEN,"BANK_DEMO_SESSION_FORBIDDEN");
        Map<String,Object> owner=parse(raw,OWNER_FIELDS);
        requireOwnerShape(owner);
        if(!Objects.equals(owner.get("system"),caller.systemKey()) || !Objects.equals(owner.get("session"),sessionId)
                || !Objects.equals(owner.get("issuer"),caller.issuer()) || !Objects.equals(owner.get("subject"),caller.subject()))
            throw failure(FORBIDDEN,"BANK_DEMO_SESSION_FORBIDDEN");
        String reference=creationKey(caller,text(owner,"request"));String referenceRaw=read(reference);
        if(referenceRaw==null || !identity(caller,text(owner,"request"),sessionId).equals(parse(referenceRaw,REF_FIELDS)))
            throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
    }

    private CreatedSession resolve(BankDemoCallerVerifier.Caller caller,String request,String reference,String raw,boolean replayed) {
        Map<String,Object> ref=parse(raw,REF_FIELDS);String sid=text(ref,"session");
        if(!identity(caller,request,sid).equals(ref) || !raw.equals(read(reference)))
            throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        String ownerRaw=read(ownerKey(sid));
        if(ownerRaw==null)throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        Map<String,Object> owner=parse(ownerRaw,OWNER_FIELDS);requireOwnerShape(owner);
        var ownerIdentity=new LinkedHashMap<>(owner);ownerIdentity.remove("createdAtEpochMilli");
        if(!ownerIdentity.equals(ref))throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        return new CreatedSession(sid,replayed);
    }

    private void requireOwnerShape(Map<String,Object> owner) {
        if(!"1".equals(owner.get("version")) || !(owner.get("createdAtEpochMilli") instanceof Long at) || at<1
                || !text(owner,"session").matches("bank-demo-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        for(String field:List.of("system","issuer","subject","request"))text(owner,field);
    }

    private String read(String key) {
        Object result;
        try { result=redis.eval(READ,List.of(key)); }
        catch(RuntimeException unavailable) { throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_UNAVAILABLE"); }
        if(!(result instanceof List<?> reply) || reply.size()!=2 || !(reply.get(1) instanceof Long ttl))
            throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        if(reply.get(0)==null || Boolean.FALSE.equals(reply.get(0))) {
            if(ttl!=-2)throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
            return null;
        }
        if(ttl!=-1)throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        return wireText(reply.get(0));
    }

    String ownerKey(String sid) { return "bank:demo-session-owner:v1:"+digest(List.of("1",verifier.systemKey(),sid)); }
    String creationKey(BankDemoCallerVerifier.Caller caller,String request) {
        return "bank:demo-session-create:v1:"+digest(List.of("1",caller.systemKey(),caller.issuer(),caller.subject(),request));
    }
    private static Map<String,Object> identity(BankDemoCallerVerifier.Caller caller,String request,String sid) {
        return Map.of("version","1","system",caller.systemKey(),"issuer",caller.issuer(),"subject",caller.subject(),"request",request,"session",sid);
    }
    private static void requireId(String value) {
        if(!BankDemoCallerVerifier.validId(value))throw new IllegalArgumentException("BANK_DEMO_CREATION_REQUEST_INVALID");
    }
    private static String text(Map<String,Object> map,String key) {
        if(!(map.get(key) instanceof String value) || !BankDemoCallerVerifier.validId(value))
            throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
        return value;
    }
    @SuppressWarnings("unchecked") private static Map<String,Object> parse(String raw,Set<String> fields) {
        try {
            if(raw.getBytes(StandardCharsets.UTF_8).length>16384)throw new IllegalArgumentException();
            Object decoded=JSON.readValue(raw,Object.class);
            if(!(decoded instanceof Map<?,?> map) || !map.keySet().equals(fields))throw new IllegalArgumentException();
            return (Map<String,Object>)map;
        } catch(Exception invalid) { throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY"); }
    }
    /** Version-1 private keys encode a JSON string tuple; no unescaped concatenation or floating numbers. */
    private static String digest(Object input) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(encode(input).getBytes(StandardCharsets.UTF_8))); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNAVAILABLE"); }
    }
    private static String wireText(Object input) {
        try {
            if(input instanceof String value && value.getBytes(StandardCharsets.UTF_8).length<=16384)return value;
            if(input instanceof byte[] bytes && bytes.length<=16384)
                return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch(java.nio.charset.CharacterCodingException invalid) { /* Refuse malformed storage bytes. */ }
        throw failure(UNAVAILABLE,"BANK_DEMO_OWNER_INTEGRITY");
    }
    private static String encode(Object input) {
        try { return JSON.writeValueAsString(input); }
        catch(Exception invalid) { throw failure(UNAVAILABLE,"BANK_DEMO_CREATION_UNAVAILABLE"); }
    }
}
