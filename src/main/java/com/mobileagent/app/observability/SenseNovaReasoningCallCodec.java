package com.mobileagent.app.observability;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletion;
import org.springframework.ai.openai.api.OpenAiApi.ChatCompletionMessage;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestClient;

import java.io.IOException;

/** Adapts the SenseNova message field at the blocking SDK response decoder. */
public final class SenseNovaReasoningCallCodec {
    private SenseNovaReasoningCallCodec() {}

    public static void configure(RestClient.Builder client) {
        client.messageConverters(converters -> converters.forEach(converter -> {
            if (converter instanceof MappingJackson2HttpMessageConverter jackson) {
                var original = jackson.getObjectMapper();
                var module = new SimpleModule().addDeserializer(ChatCompletionMessage.class,
                        new ProviderMessageDecoder(original.readerFor(ChatCompletionMessage.class)));
                var scoped = original.copy().registerModule(module);
                jackson.registerObjectMappersForType(ChatCompletion.class,
                        mappers -> mappers.put(MediaType.APPLICATION_JSON, scoped));
            }
        }));
    }

    private static final class ProviderMessageDecoder extends JsonDeserializer<ChatCompletionMessage> {
        private final ObjectReader delegate;

        private ProviderMessageDecoder(ObjectReader delegate) {
            this.delegate = delegate;
        }

        @Override
        public ChatCompletionMessage deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            JsonNode value = parser.readValueAsTree();
            if (value instanceof ObjectNode message) {
                SenseNovaReasoningSseReader.aliasReasoning(message);
            }
            return delegate.readValue(value);
        }
    }
}
