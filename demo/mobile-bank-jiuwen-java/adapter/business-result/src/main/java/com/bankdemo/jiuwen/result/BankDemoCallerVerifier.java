package com.bankdemo.jiuwen.result;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.*;
import java.util.function.Supplier;

/** Explicit Demo identity domain. Provisioned digests are not observation or LLM credentials. */
public final class BankDemoCallerVerifier {
    public enum Kind { UNAUTHENTICATED, FORBIDDEN, UNAVAILABLE }
    public static final class Failure extends RuntimeException {
        private final Kind kind;
        private Failure(Kind kind, String code) { super(code); this.kind=kind; }
        public Kind kind() { return kind; }
    }
    public record Credential(String digest, String issuer, String subject, long credentialVersion,
                             boolean enabled, long notBeforeEpochMilli, long expiresAtEpochMilli) {
        public Credential {
            if(digest==null || !digest.matches("[a-f0-9]{64}") || !validId(issuer) || !validId(subject)
                    || credentialVersion<1 || notBeforeEpochMilli<0 || expiresAtEpochMilli<=notBeforeEpochMilli)
                throw new IllegalArgumentException("BANK_DEMO_CATALOG_INVALID");
        }
    }
    public record Caller(String systemKey, String issuer, String subject, long credentialVersion) { }

    private final String systemKey;
    private final Supplier<List<Credential>> catalog;
    private final Clock clock;

    /** The deployment supplies an explicit system-scoped catalog; there is no default usable caller. */
    public BankDemoCallerVerifier(String deploymentKind, String systemKey,
                                  Supplier<List<Credential>> catalog, Clock clock) {
        if(!"DEMO_SIMULATION".equals(deploymentKind) || !validId(systemKey))
            throw new IllegalArgumentException("BANK_DEMO_IDENTITY_PROFILE_REQUIRED");
        this.systemKey=systemKey;this.catalog=Objects.requireNonNull(catalog);this.clock=Objects.requireNonNull(clock);
        snapshot();
    }

    public String systemKey() { return systemKey; }

    /** Actual request Authorization only. No identity header, public task or session can supply a caller. */
    public Caller verify(String authorization) {
        if(authorization==null || !authorization.matches("(?i)Bearer [A-Za-z0-9_-]{43,128}"))
            throw failure(Kind.UNAUTHENTICATED,"BANK_DEMO_AUTH_REQUIRED");
        byte[] digest;
        try { digest=MessageDigest.getInstance("SHA-256").digest(authorization.substring(7).getBytes(StandardCharsets.UTF_8)); }
        catch(java.security.NoSuchAlgorithmException impossible) { throw failure(Kind.UNAVAILABLE,"BANK_DEMO_AUTH_UNAVAILABLE"); }
        var configured=snapshot();long now;
        try { now=clock.millis(); }
        catch(RuntimeException unavailable) { throw failure(Kind.UNAVAILABLE,"BANK_DEMO_AUTH_UNAVAILABLE"); }
        if(now<0)throw failure(Kind.UNAVAILABLE,"BANK_DEMO_AUTH_UNAVAILABLE");
        Credential match=null;
        for(var item:configured) {
            boolean same=MessageDigest.isEqual(digest,HexFormat.of().parseHex(item.digest()));
            if(same && item.enabled() && now>=item.notBeforeEpochMilli() && now<item.expiresAtEpochMilli())match=item;
        }
        if(match==null)throw failure(Kind.UNAUTHENTICATED,"BANK_DEMO_AUTH_REJECTED");
        return new Caller(systemKey,match.issuer(),match.subject(),match.credentialVersion());
    }

    private List<Credential> snapshot() {
        try {
            var result=List.copyOf(catalog.get());var digests=new HashSet<String>();
            if(result.size()>1024)throw new IllegalStateException();
            for(var item:result)if(!digests.add(item.digest()))throw new IllegalStateException();
            return result;
        } catch(RuntimeException unavailable) { throw failure(Kind.UNAVAILABLE,"BANK_DEMO_CATALOG_UNAVAILABLE"); }
    }

    static Failure failure(Kind kind,String code) { return new Failure(kind,code); }
    static boolean validId(String value) {
        return value!=null && !value.isBlank() && value.length()<=512 && value.equals(value.strip())
                && value.chars().noneMatch(Character::isISOControl) && StandardCharsets.UTF_8.newEncoder().canEncode(value);
    }
}
