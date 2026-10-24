package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;

/** Fake only the external HTTP peer; ACK identity is derived from the submitted definition. */
final class GraphReplies {
    static GraphPublisher.Reply reply(String path, byte[] request, int status) throws Exception {
        if (path.endsWith("graph-topologies") && status == 200) {
            var definition = new ObjectMapper().readTree(request).path("definition");
            var mapper = new ObjectMapper().enable(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
            byte[] canonical = mapper.writeValueAsBytes(mapper.convertValue(definition, java.util.Map.class));
            String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(canonical));
            return new GraphPublisher.Reply(status, "{\"revision\":17,\"contentHash\":\"" + hash + "\"}");
        }
        return new GraphPublisher.Reply(status, status == 200 ? "{\"accepted\":true}" : "{}");
    }
}
