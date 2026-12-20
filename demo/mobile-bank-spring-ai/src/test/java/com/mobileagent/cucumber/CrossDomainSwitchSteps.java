package com.mobileagent.cucumber;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.MemoryStoreService;
import com.mobilebank.memory.session.SessionStateInterface;
import io.cucumber.java.After;
import io.cucumber.java.Before;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.junit.jupiter.api.Assertions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

public class CrossDomainSwitchSteps {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MemoryStoreService memoryStoreService;

    @Autowired
    private MemorySessionManager<SessionStateInterface> sessionManager;

    private String sessionId;
    private String userId;
    private String lastResponseContent;
    private Map<String, String> messageDomains = new HashMap<>();

    @Before
    public void setUp() {
        sessionId = UUID.randomUUID().toString();
        userId = "user_" + sessionId.replace("-", "_");
        messageDomains.clear();
        lastResponseContent = null;
    }

    @After
    public void tearDown() {
        //memoryStoreService.deleteMessagesBySession(sessionId);
    }

    @Given("用户开始一个新会话")
    public void 用户开始一个新会话() {
        System.out.println("[Cucumber] 开始新会话: " + sessionId);
    }

    @When("用户输入 {string}")
    public void 用户输入(String message) {
        String url = "http://localhost:" + port + "/api/bank/chat?sessionId=" + sessionId;

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, String>> entity = new HttpEntity<>(Map.of("message", message), headers);

        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());

        System.out.println("[Cucumber] 用户: " + message + " → HTTP状态: " + response.getStatusCode() + ", 响应体: " + response.getBody());

        try {
            JsonNode result = objectMapper.readTree(response.getBody());
            
            if (result.has("content") && !result.get("content").isNull()) {
                lastResponseContent = result.get("content").asText();
            } else if (result.has("question") && !result.get("question").isNull()) {
                lastResponseContent = result.get("question").asText();
            } else {
                lastResponseContent = "";
            }
            
            if (result.has("intent") && !result.get("intent").isNull()) {
                messageDomains.put(message, result.get("intent").asText());
            }
            
            System.out.println("[Cucumber] 用户: " + message + " → 响应: " + lastResponseContent + ", intent: " + (result.has("intent") && !result.get("intent").isNull() ? result.get("intent").asText() : "null"));
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse response: " + response.getBody(), e);
        }
    }

    @Then("系统响应应包含 {string}")
    public void 系统响应应包含(String expected) {
        assertThat("响应内容: " + lastResponseContent, lastResponseContent, containsString(expected));
    }

    @And("用户消息 {string} 的 domain 应为 {string}")
    public void 用户消息的_domain_应为(String message, String expectedDomain) {
        String actualDomain = messageDomains.get(message);
        Assertions.assertEquals(expectedDomain, actualDomain, "消息 '" + message + "' 的 domain 应为 " + expectedDomain + ", 实际为 " + actualDomain);
    }

    @Then("数据库中应有 {int} 条记录")
    public void 数据库中应有条记录(int expectedCount) {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadArchivedRecords(userId, 1000);
        Assertions.assertEquals(expectedCount, records.size(), "数据库记录数应为 " + expectedCount + ", 实际为 " + records.size());
        System.out.println("[Cucumber] 数据库记录数(userId=" + userId + "): " + records.size());
    }

    @Then("消息类型统计应为: agent={int}, agent_summary={int}, assistant={int}, system={int}, user={int}")
    public void 消息类型统计应为(int agentCount, int agentSummaryCount, int assistantCount, int systemCount, int userCount) {
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadArchivedRecords(userId, 1000);
        
        Map<String, Integer> stats = new HashMap<>();
        stats.put("agent", 0);
        stats.put("agent_summary", 0);
        stats.put("assistant", 0);
        stats.put("system", 0);
        stats.put("user", 0);
        
        for (MemoryRecord record : records) {
            String type = record.getMsgType();
            stats.merge(type, 1, Integer::sum);
        }
        
        Assertions.assertEquals(agentCount, stats.get("agent"), "agent 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(agentSummaryCount, stats.get("agent_summary"), "agent_summary 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(assistantCount, stats.get("assistant"), "assistant 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(systemCount, stats.get("system"), "system 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(userCount, stats.get("user"), "user 计数不匹配, 实际: " + stats);
        
        System.out.println("[Cucumber] 消息类型统计(冷存储, userId=" + userId + "): " + stats);
    }

    @Then("热存储消息类型统计应为: assistant={int}, agent_summary={int}, user={int}")
    public void 热存储消息类型统计应为(int assistantCount, int agentSummaryCount, int userCount) {
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadRecentRecords(userId, 1000);
        
        Map<String, Integer> stats = new HashMap<>();
        stats.put("assistant", 0);
        stats.put("agent_summary", 0);
        stats.put("user", 0);
        
        for (MemoryRecord record : records) {
            String type = record.getMsgType();
            stats.merge(type, 1, Integer::sum);
        }
        
        Assertions.assertEquals(assistantCount, stats.get("assistant"), "热存储 assistant 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(agentSummaryCount, stats.get("agent_summary"), "热存储 agent_summary 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(userCount, stats.get("user"), "热存储 user 计数不匹配, 实际: " + stats);
        
        System.out.println("[Cucumber] 消息类型统计(热存储, userId=" + userId + "): " + stats);
    }
    
    private String getUserId() {
        return "user_" + sessionId.replace("-", "_");
    }
    
    @Then("打印数据库中所有记录")
    public void 打印数据库中所有记录() {
        List<MemoryRecord> records = memoryStoreService.loadArchivedRecordsBySessionId(sessionId, 1000);
        System.out.println("[Cucumber] === 数据库记录 ===");
        System.out.println("总记录数: " + records.size());
        for (MemoryRecord record : records) {
            System.out.println("UUID: " + record.getUuid() + 
                               ", Type: " + record.getMsgType() + 
                               ", Level: " + record.getAgentLevel() + 
                               ", Domain: " + record.getDomain() + 
                               ", Agent: " + record.getAgent() + 
                               ", UserId: " + record.getUserId() + 
                               ", Content: " + (record.getContent() != null && record.getContent().length() > 50 ? record.getContent().substring(0, 50) + "..." : record.getContent()));
        }
        System.out.println("[Cucumber] === 数据库记录结束 ===");
    }

    @Then("热存储应有 {int} 条记录")
    public void 热存储应有条记录(int expectedCount) {
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadRecentRecords(userId, 1000);
        Assertions.assertEquals(expectedCount, records.size(), "热存储记录数应为 " + expectedCount + ", 实际为 " + records.size());
        System.out.println("[Cucumber] 热存储记录数(userId=" + userId + "): " + records.size());
    }

    @Then("冷存储应有 {int} 条记录")
    public void 冷存储应有条记录(int expectedCount) {
        try {
            Thread.sleep(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadArchivedRecords(userId, 1000);
        Assertions.assertEquals(expectedCount, records.size(), "冷存储记录数应为 " + expectedCount + ", 实际为 " + records.size());
        System.out.println("[Cucumber] 冷存储记录数(userId=" + userId + "): " + records.size());
    }

    @Then("热存储消息类型统计为: user={int}, assistant={int}, agent_summary={int}")
    public void 热存储消息类型统计为(int userCount, int assistantCount, int agentSummaryCount) {
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadRecentRecords(userId, 1000);
        
        Map<String, Integer> stats = new HashMap<>();
        stats.put("user", 0);
        stats.put("assistant", 0);
        stats.put("agent_summary", 0);
        
        for (MemoryRecord record : records) {
            String type = record.getMsgType();
            stats.merge(type, 1, Integer::sum);
        }
        
        Assertions.assertEquals(userCount, stats.get("user"), "热存储 user 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(assistantCount, stats.get("assistant"), "热存储 assistant 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(agentSummaryCount, stats.get("agent_summary"), "热存储 agent_summary 计数不匹配, 实际: " + stats);
        
        System.out.println("[Cucumber] 热存储消息类型统计(userId=" + userId + "): " + stats);
    }

    @Then("冷存储消息类型统计为: user={int}, assistant={int}, system={int}, agent={int}, agent_summary={int}")
    public void 冷存储消息类型统计为(int userCount, int assistantCount, int systemCount, int agentCount, int agentSummaryCount) {
        String userId = getUserId();
        List<MemoryRecord> records = memoryStoreService.loadArchivedRecords(userId, 1000);
        
        Map<String, Integer> stats = new HashMap<>();
        stats.put("user", 0);
        stats.put("assistant", 0);
        stats.put("system", 0);
        stats.put("agent", 0);
        stats.put("agent_summary", 0);
        
        for (MemoryRecord record : records) {
            String type = record.getMsgType();
            stats.merge(type, 1, Integer::sum);
        }
        
        Assertions.assertEquals(userCount, stats.get("user"), "冷存储 user 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(assistantCount, stats.get("assistant"), "冷存储 assistant 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(systemCount, stats.get("system"), "冷存储 system 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(agentCount, stats.get("agent"), "冷存储 agent 计数不匹配, 实际: " + stats);
        Assertions.assertEquals(agentSummaryCount, stats.get("agent_summary"), "冷存储 agent_summary 计数不匹配, 实际: " + stats);
        
        System.out.println("[Cucumber] 冷存储消息类型统计(userId=" + userId + "): " + stats);
    }
}