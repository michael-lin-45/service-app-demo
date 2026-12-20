package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;

/** Strict source-control requests. Request data and fingerprints are never authority. */
public final class RawSourceMetadataRequestCodec {
    public static final String ROOT = "/api/v1/raw-reasoning-source";
    private static final ObjectMapper JSON = new ObjectMapper();
    private RawSourceMetadataRequestCodec() { }

    public static URI origin(URI uri) {
        if (uri == null || !"https".equals(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || uri.getPort() > 65535 || (!"".equals(uri.getRawPath()) && !"/".equals(uri.getRawPath()))) {
            throw invalid();
        }
        return URI.create("https://" + uri.getRawAuthority());
    }

    public static URI endpoint(URI trustedOrigin, boolean claim) {
        return origin(trustedOrigin).resolve(ROOT + (claim ? "/claim" : "/lease"));
    }

    public static byte[] lease(String approvalRef) {
        identifier(approvalRef);
        return bytes(java.util.Map.of("approvalRef", approvalRef));
    }

    public static byte[] claim(RawMetadataPreparation.Context context) {
        if (context == null || context.invocation() == null || context.profile() == null) throw invalid();
        var invocation = context.invocation();
        if (invocation.traceId() == null || !invocation.traceId().matches("[0-9a-f]{32}")
                || invocation.spanId() == null || !invocation.spanId().matches("[0-9a-f]{16}")
                || invocation.traceId().equals("0".repeat(32)) || invocation.spanId().equals("0".repeat(16))) throw invalid();
        identifier(invocation.invocationId());
        var profile = context.profile();
        identifier(profile.id()); identifier(profile.revision());
        var fields = new LinkedHashMap<String, Object>();
        fields.put("traceId", invocation.traceId());
        fields.put("spanId", invocation.spanId());
        fields.put("invocationId", invocation.invocationId());
        fields.put("profileId", profile.id());
        fields.put("profileRevision", profile.revision());
        fields.put("routeFingerprint", routeFingerprint(profile));
        return bytes(fields);
    }

    public static String routeFingerprint(ReasoningCapture.RawProfile profile) {
        if (profile == null || profile.endpoint() == null || profile.endpoint().getHost() == null
                || profile.endpoint().getUserInfo() != null || profile.endpoint().getQuery() != null
                || profile.endpoint().getFragment() != null || profile.model() == null || profile.model().isBlank()
                || profile.model().length() > 256 || !profile.model().equals(profile.model().strip())) throw invalid();
        identifier(profile.vendor()); identifier(profile.protocol()); identifier(profile.mode());
        identifier(profile.id()); identifier(profile.revision());
        byte[] canonical = bytes(List.of("raw-route-v1", profile.vendor(), profile.protocol(),
                profile.endpoint().toASCIIString(), profile.model(), profile.mode(), profile.id(), profile.revision()));
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw invalid(); }
        finally { Arrays.fill(canonical, (byte) 0); }
    }

    private static byte[] bytes(Object value) {
        try {
            byte[] result = JSON.writeValueAsString(value).getBytes(StandardCharsets.UTF_8);
            if (result.length > 4096) { Arrays.fill(result, (byte) 0); throw invalid(); }
            return result;
        } catch (java.io.IOException error) { throw invalid(); }
    }
    static void identifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._:-]{1,128}")) throw invalid();
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Invalid RAW metadata request"); }
}
