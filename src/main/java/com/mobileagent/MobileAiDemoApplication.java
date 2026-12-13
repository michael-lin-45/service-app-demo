package com.mobileagent;

import com.mobilebank.cohort.NativeTurnRoster;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class MobileAiDemoApplication {

    @Bean
    NativeTurnRoster nativeTurnRoster(@Value("${BANK_NATIVE_TURN_READ_TOKEN:}") String token,
                                      com.mobileagent.app.observability.AnswerPresentedPublisher publisher) {
        // The token only guards the legacy reverse-read endpoint; admission and the
        // Settled-Turn Push below work without it (push auth = OBS_INGEST_TOKEN).
        NativeTurnRoster roster = new NativeTurnRoster("mbank-demo", "mobile-ai-bank-agent", token);
        // Settled-Turn Push: every closed turn leaves this process once, with its closure triple.
        roster.onSettled(publisher::publishSettledTurn);
        return roster;
    }

    public static void main(String[] args) {
        SpringApplication.run(MobileAiDemoApplication.class, args);
    }
}
