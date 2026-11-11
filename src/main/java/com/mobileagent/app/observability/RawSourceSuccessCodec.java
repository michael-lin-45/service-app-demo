package com.mobileagent.app.observability;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Private v2 response-shape candidate. Bytes never authenticate a server, source, approval or grant. */
public final class RawSourceSuccessCodec {
    public static final int MAX_RESPONSE_BYTES=4096;
    private static final ObjectMapper JSON=new ObjectMapper(new JsonFactory().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION));
    private RawSourceSuccessCodec(){}
    public static final class LeaseSuccess implements AutoCloseable {
        private byte[] capability;
        private final Instant expiresAt;
        private LeaseSuccess(byte[] capability,Instant expiresAt){this.capability=capability;this.expiresAt=expiresAt;}
        public int sourceProtocolVersion(){return 2;}
        public Instant expiresAt(){return expiresAt;}
        /** Caller owns returned copy and must erase it. The codec does not retain the HTTP input body. */
        public synchronized byte[] copyCapability(){if(capability==null)throw invalid();return capability.clone();}
        @Override public synchronized void close(){if(capability!=null)Arrays.fill(capability,(byte)0);capability=null;}
        @Override public String toString(){return "RawSourceLeaseSuccess[version=2,capability=REDACTED]";}
    }
    public record ClaimSuccess(int sourceProtocolVersion,UUID claimId,Instant expiresAt){
        public ClaimSuccess {if(sourceProtocolVersion!=2||claimId==null||expiresAt==null)throw invalid();}
        private ClaimSuccess(UUID claimId,Instant expiresAt){this(2,claimId,expiresAt);}
        @Override public String toString(){return "RawSourceClaimSuccess[version=2]";}
    }
    public static LeaseSuccess decodeLease(byte[] body,int length,Instant now,Instant approvedUntil){
        byte[] secret=null;
        try{
            JsonNode root=object(body,length,Set.of("sourceProtocolVersion","capability","expiresAt"));
            Instant expires=expires(root,now,approvedUntil);if(!expires.equals(approvedUntil))throw invalid();
            JsonNode token=root.get("capability");if(!token.isTextual())throw invalid();
            String encoded=token.textValue();if(encoded.length()!=43||!encoded.matches("[A-Za-z0-9_-]{43}"))throw invalid();
            secret=Base64.getUrlDecoder().decode(encoded);
            if(secret.length!=32||!Base64.getUrlEncoder().withoutPadding().encodeToString(secret).equals(encoded))throw invalid();
            LeaseSuccess result=new LeaseSuccess(secret,expires);secret=null;return result;
        }catch(RuntimeException ignored){throw invalid();}
        finally{if(secret!=null)Arrays.fill(secret,(byte)0);}
    }
    public static ClaimSuccess decodeClaim(byte[] body,int length,Instant now,Instant immutableLeaseDeadline){
        try{
            JsonNode root=object(body,length,Set.of("sourceProtocolVersion","claimId","expiresAt"));
            Instant expires=expires(root,now,immutableLeaseDeadline);
            JsonNode id=root.get("claimId");if(!id.isTextual())throw invalid();String value=id.textValue();
            UUID uuid=UUID.fromString(value);if(!uuid.toString().equals(value))throw invalid();
            return new ClaimSuccess(uuid,expires);
        }catch(RuntimeException ignored){throw invalid();}
    }
    /** Server owner supplies its persisted-in-memory first claim instant, never now again on a retry. */
    public static ClaimSuccess serverClaim(java.util.UUID serverClaimId,Instant trustedFirstClaimAt,Instant approvedUntil){
        Objects.requireNonNull(serverClaimId);Objects.requireNonNull(trustedFirstClaimAt);Objects.requireNonNull(approvedUntil);
        if(!trustedFirstClaimAt.isBefore(approvedUntil))throw invalid();
        Instant deadline=trustedFirstClaimAt.plusSeconds(900);
        return new ClaimSuccess(serverClaimId,deadline.isBefore(approvedUntil)?deadline:approvedUntil);
    }
    /** Exact validation is available only when a trusted owner supplies its actual immutable window deadline. */
    public static ClaimSuccess decodeClaim(byte[] body,int length,Instant now,Instant leaseDeadline,Instant trustedWindowDeadline){
        ClaimSuccess value=decodeClaim(body,length,now,leaseDeadline);
        if(!value.expiresAt().equals(trustedWindowDeadline))throw invalid();
        return value;
    }
    private static JsonNode object(byte[] body,int length,Set<String> fields){
        if(body==null||length<2||length>MAX_RESPONSE_BYTES||length>body.length
                ||(length>=3&&(body[0]&255)==239&&(body[1]&255)==187&&(body[2]&255)==191))throw invalid();
        try(var parser=JSON.getFactory().createParser(body,0,length)){
            JsonNode root=JSON.readTree(parser);if(root==null||!root.isObject()||parser.nextToken()!=null)throw invalid();
            var actual=new java.util.HashSet<String>();root.fieldNames().forEachRemaining(actual::add);if(!actual.equals(fields))throw invalid();
            var version=root.get("sourceProtocolVersion");if(!version.isIntegralNumber()||!version.canConvertToInt()||version.intValue()!=2)throw invalid();
            return root;
        }catch(java.io.IOException|RuntimeException ignored){throw invalid();}
    }
    private static Instant expires(JsonNode root,Instant now,Instant ceiling){
        Objects.requireNonNull(now);Objects.requireNonNull(ceiling);var value=root.get("expiresAt");if(!value.isTextual())throw invalid();
        String text=value.textValue();Instant result=Instant.parse(text);
        if(!result.toString().equals(text)||!now.isBefore(result)||result.isAfter(ceiling))throw invalid();
        return result;
    }
    private static IllegalArgumentException invalid(){return new IllegalArgumentException("Invalid RAW source response");}
}
