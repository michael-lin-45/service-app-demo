package com.mobileagent.cucumber;

import io.cucumber.java.en.Given;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SmokeSteps {

    @Given("a minimal test step")
    public void a_minimal_test_step() {
        assertTrue(true, "Cucumber glue scanning works!");
        System.out.println("[SmokeTest] Cucumber glue scanning works!");
    }
}
