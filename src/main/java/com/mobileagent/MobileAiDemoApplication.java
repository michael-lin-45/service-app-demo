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
        NativeTurnRoster roster = new NativeTurnRoster("mbank-demo", "mobile-ai-bank-agent", token);
        // Settled-Turn Push: every closed turn leaves this process once, with its closure triple.
        // No reverse read token is required for the platform to produce RUN-016 / AGT-002.
        roster.onSettled(publisher::publishSettledTurn);
        return roster;
    }

    public static void main(String[] args) {
        SpringApplication.run(MobileAiDemoApplication.class, args);
    }
}
