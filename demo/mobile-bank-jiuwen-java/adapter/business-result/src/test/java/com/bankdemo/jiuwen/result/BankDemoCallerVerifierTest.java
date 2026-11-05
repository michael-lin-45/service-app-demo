package com.bankdemo.jiuwen.result;

import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class BankDemoCallerVerifierTest {
    static final long NOW=Instant.parse("2026-11-05T00:00:00Z").toEpochMilli();
    static final Clock CLOCK=Clock.fixed(Instant.ofEpochMilli(NOW),ZoneOffset.UTC);
    static String opaque() { byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch(NoSuchAlgorithmException impossible) { throw new AssertionError(); }
    }
    static BankDemoCallerVerifier.Credential credential(String value,String subject,long version,boolean enabled) {
        return new BankDemoCallerVerifier.Credential(digest(value),"owned-issuer",subject,version,enabled,NOW-1000,NOW+60_000);
    }
    static BankDemoCallerVerifier verifier(List<BankDemoCallerVerifier.Credential> values) {
        return new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",()->values,CLOCK);
    }

    @Test void explicitProfileAndProvisionedDigestAreRequired() {
        for(String kind:Arrays.asList(null,"DEMO","LIVE",""))
            assertThatThrownBy(()->new BankDemoCallerVerifier(kind,"owned-bank",List::of,CLOCK))
                    .hasMessage("BANK_DEMO_IDENTITY_PROFILE_REQUIRED");
        assertThatThrownBy(()->verifier(List.of()).verify("Bearer "+opaque()))
                .hasMessage("BANK_DEMO_AUTH_REJECTED");
    }
    @Test void onlyActualOpaqueCredentialSuppliesTheSystemScopedCaller() {
        String value=opaque();var verifier=verifier(List.of(credential(value,"alice",7,true)));
        var caller=verifier.verify("Bearer "+value);
        assertThat(caller).isEqualTo(new BankDemoCallerVerifier.Caller("owned-bank","owned-issuer","alice",7));
        assertThat(verifier.verify("bearer "+value)).isEqualTo(caller);
        assertThatThrownBy(()->verifier.verify("Bearer "+opaque())).hasMessage("BANK_DEMO_AUTH_REJECTED");
    }
    @Test void malformedHeadersAndPublicIdentityClaimsNeverAuthenticate() {
        String value=opaque();var verifier=verifier(List.of(credential(value,"alice",1,true)));
        for(String header:Arrays.asList(null,"","alice","X-User alice","{\"subject\":\"alice\"}",
                "Bearer ","Bearer  "+value,"Bearer "+value+" ","Bearer "+value+",other","Bearer "+value+"\r\n"))
            assertThatThrownBy(()->verifier.verify(header)).hasMessage("BANK_DEMO_AUTH_REQUIRED");
    }
    @Test void revocationAndRotationAreReadAgainOnEveryRequest() {
        String first=opaque(),second=opaque();var source=new AtomicReference<>(List.of(credential(first,"alice",1,true)));
        var verifier=new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",source::get,CLOCK);
        assertThat(verifier.verify("Bearer "+first).credentialVersion()).isEqualTo(1);
        source.set(List.of(credential(first,"alice",1,false),credential(second,"alice",2,true)));
        assertThatThrownBy(()->verifier.verify("Bearer "+first)).hasMessage("BANK_DEMO_AUTH_REJECTED");
        assertThat(verifier.verify("Bearer "+second).credentialVersion()).isEqualTo(2);
    }
    @Test void validityStartsInclusivelyAndExpiresExclusively() {
        String value=opaque();var row=new BankDemoCallerVerifier.Credential(digest(value),"owned-issuer","alice",1,true,NOW,NOW+1);
        assertThat(verifier(List.of(row)).verify("Bearer "+value).subject()).isEqualTo("alice");
        for(long time:List.of(NOW-1,NOW+1)) {
            var verifier=new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",()->List.of(row),Clock.fixed(Instant.ofEpochMilli(time),ZoneOffset.UTC));
            assertThatThrownBy(()->verifier.verify("Bearer "+value)).hasMessage("BANK_DEMO_AUTH_REJECTED");
        }
    }
    @Test void duplicateDigestsAndUnavailableOrOversizedCatalogsFailClosed() {
        String value=opaque();var row=credential(value,"alice",1,true);
        assertThatThrownBy(()->verifier(List.of(row,credential(value,"bob",1,false)))).hasMessage("BANK_DEMO_CATALOG_UNAVAILABLE");
        assertThatThrownBy(()->new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",()->{throw new IllegalStateException();},CLOCK))
                .hasMessage("BANK_DEMO_CATALOG_UNAVAILABLE");
        var rows=new ArrayList<BankDemoCallerVerifier.Credential>();
        for(int i=0;i<1025;i++)rows.add(credential("controlled-digest-input-"+i,"alice",i+1,true));
        assertThatThrownBy(()->verifier(rows)).hasMessage("BANK_DEMO_CATALOG_UNAVAILABLE");
    }
    @Test void aLaterInvalidCatalogCannotReuseAnEarlierAuthenticatedCaller() {
        String value=opaque();var row=credential(value,"alice",1,true);var source=new AtomicReference<>(List.of(row));
        var verifier=new BankDemoCallerVerifier("DEMO_SIMULATION","owned-bank",source::get,CLOCK);
        verifier.verify("Bearer "+value);source.set(List.of(row,row));
        assertThatThrownBy(()->verifier.verify("Bearer "+value)).hasMessage("BANK_DEMO_CATALOG_UNAVAILABLE");
    }
    @Test void failuresNeverEchoTheActualRequestCredential() {
        String value=opaque();RuntimeException observed=catchRuntimeException(()->verifier(List.of()).verify("Bearer "+value));
        assertThat(observed).isInstanceOf(BankDemoCallerVerifier.Failure.class);
        assertThat(observed.getMessage().contains(value)).isFalse();assertThat(observed.getCause()).isNull();
        assertThat(((BankDemoCallerVerifier.Failure)observed).kind()).isEqualTo(BankDemoCallerVerifier.Kind.UNAUTHENTICATED);
    }
}
