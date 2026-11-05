package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class P05WireIdentityTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temp;

    @Test
    void attachesAllFiveKeysPlusSamplingAndSequence() {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("type", "CHUNK");
        var identity = P05WireIdentity.of("s1", "t1", "r1", "tr1", "a1", true);

        identity.attach(event, 2);

        assertThat(event).containsEntry("type", "CHUNK")
                .containsEntry("session_id", "s1")
                .containsEntry("turn_id", "t1")
                .containsEntry("request_id", "r1")
                .containsEntry("trace_id", "tr1")
                .containsEntry("attempt_id", "a1")
                .containsEntry("trace_sampled", true)
                .containsEntry("event_seq", 2);
    }

    @Test
    void missingAttemptAndTraceStayMissingInsteadOfPlaceholder() {
        Map<String, Object> event = new LinkedHashMap<>();
        var identity = P05WireIdentity.of("s1", "t1", "r1", null, null, false);

        identity.attach(event, 1);

        assertThat(event).doesNotContainKeys("attempt_id", "trace_id");
        assertThat(event).containsEntry("trace_sampled", false).containsEntry("event_seq", 1);
    }

    @Test
    void journalWritesHonestTimelineWithoutFakeAttempt() throws Exception {
        var journal = P05EvidenceJournal.of(temp);
        journal.recordTurn(new P05EvidenceJournal.Turn("s1", "t1", "r1", "tr1", null,
                "completed", 200L, 300L, null));

        Path dir = temp.resolve("s1").resolve("r1");
        JsonNode timeline = MAPPER.readTree(Files.readString(dir.resolve("timeline.json")));
        assertThat(timeline.path("session_id").asText()).isEqualTo("s1");
        assertThat(timeline.path("turns").get(0).path("attempts")).isEmpty();
        assertThat(timeline.path("turns").get(0).path("turn_id").asText()).isEqualTo("t1");

        JsonNode root = MAPPER.readTree(Files.readString(dir.resolve("root-terminal.json")));
        JsonNode rootEvent = root.path("events").get(0);
        assertThat(rootEvent.has("attempt_id")).isFalse();
        assertThat(rootEvent.path("status").asText()).isEqualTo("completed");
        // 没有 controller/scheduler 完成信号源时不写 ctrl-signal.json，避免 0 冒充。
        assertThat(Files.exists(dir.resolve("ctrl-signal.json"))).isFalse();
    }

    @Test
    void journalKeepsAttemptAndModelEndOnlyWhenRealSourceExists() throws Exception {
        var journal = P05EvidenceJournal.of(temp);
        journal.recordTurn(new P05EvidenceJournal.Turn("s1", "t1", "r1", "tr1", "a1",
                "completed", 200L, 300L, 100L));

        Path dir = temp.resolve("s1").resolve("r1");
        JsonNode attempt = MAPPER.readTree(Files.readString(dir.resolve("timeline.json")))
                .path("turns").get(0).path("attempts").get(0);
        assertThat(attempt.path("attempt_id").asText()).isEqualTo("a1");
        assertThat(attempt.path("gateway_write").path("attempt_id").asText()).isEqualTo("a1");
        assertThat(attempt.path("model_stream_end").path("at_ms").asLong()).isEqualTo(100L);
    }
}
