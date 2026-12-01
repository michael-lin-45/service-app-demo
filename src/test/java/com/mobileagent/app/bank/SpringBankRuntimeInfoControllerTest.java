package com.mobileagent.app.bank;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SpringBankRuntimeInfoControllerTest {

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new SpringBankRuntimeInfoController()).build();

    @Test
    void exposesOnlyTheArtifactIdentityWithoutUsingTheRequestedIdentity() throws Exception {
        mvc.perform(get("/api/bank/runtime-info").queryParam("system_key", "mobile-bank-jiuwen-java")
                        .header("X-System-Key", "another-bank"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(content().json("""
                        {"system_key":"mbank-demo","producer":"mobile-ai-bank-agent","framework":"spring-ai"}
                        """, org.springframework.test.json.JsonCompareMode.STRICT));
    }

    @Test
    void rejectsWrites() throws Exception {
        mvc.perform(post("/api/bank/runtime-info"))
                .andExpect(status().isMethodNotAllowed());
    }
}
