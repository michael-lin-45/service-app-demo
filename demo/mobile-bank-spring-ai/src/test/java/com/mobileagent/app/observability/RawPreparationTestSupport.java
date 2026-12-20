package com.mobileagent.app.observability;
import java.nio.charset.StandardCharsets;import java.net.URI;import org.springframework.http.*;import org.springframework.web.reactive.function.client.*;import org.springframework.core.io.buffer.DefaultDataBufferFactory;import reactor.core.publisher.Flux;
/** Test-only protocol atoms; no copied historical test matrix or logical gate. */
final class RawPreparationTestSupport {
    static final URI BASE=URI.create("https://fixture.invalid/v1/chat/completions");static final String MODEL="fixture-model";
    static byte[] bytes(String s){return s.getBytes(StandardCharsets.UTF_8);}
    static String json(boolean stream,String raw,String finish){String v=raw==null?"":",\"reasoning\":\""+raw.replace("\\","\\\\").replace("\"","\\\"").replace("\n","\\n")+"\"";return "{\"model\":\""+MODEL+"\",\"choices\":[{\"index\":0,\""+(stream?"delta":"message")+"\":{\"content\":\"business\""+v+"},\"finish_reason\":"+(finish==null?"null":"\""+finish+"\"")+"}]}";}
    static String event(String json){return "data: "+json+"\n\n";}
    static ClientRequest request(){return ClientRequest.create(HttpMethod.POST,BASE).build();}
    static ClientResponse response(String... values){return ClientResponse.create(HttpStatus.OK).header("Content-Type","text/event-stream").body(Flux.fromArray(values).map(s->new DefaultDataBufferFactory().wrap(bytes(s)))).build();}
}
