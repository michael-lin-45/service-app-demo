import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.AgentSpanContext;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.Span;
import java.util.Map;

/** Synthetic security faults only. Not a banking result or historical record. */
public class TelemetryBoundaryProbe {
    public static void main(String[] args) throws Exception {
        TurnContext.bindCurrent(new TurnContext.Frozen("security-boundary-fixture", "en-US", null));
        var context = AgentSpanContext.openRouterSpan("L0", "DomainRouter", "security-boundary-fixture", null, "fixture only");
        String governed = Span.current().getSpanContext().getTraceId();
        context.commitIntent("SECURITY_FIXTURE", Map.of(
                "display.name", "Boundary probe phone=13800138000 password=NON_SECRET_SENTINEL " + "x".repeat(700),
                "display.locale", "en-US", "unknown.fixture", "UNKNOWN_ATTRIBUTE_SENTINEL",
                "password", "DENIED_SECRET_SENTINEL", "ai.io.prompt", "DENIED_BODY_SENTINEL"));
        TurnContext.bindCurrent(null);
        Span external = GlobalOpenTelemetry.getTracer("external-fixture").spanBuilder("Legacy external fixture").startSpan();
        String legacy = external.getSpanContext().getTraceId();
        external.setAttribute("fixture.provenance", "synthetic external SDK; not historical banking data");
        external.end();
        System.out.println("PROBE_GOVERNED_TRACE=" + governed);
        System.out.println("PROBE_EXTERNAL_TRACE=" + legacy);
        // Allow the real Java agent's exporter to deliver before process exit.
        Thread.sleep(3000);
    }
}
