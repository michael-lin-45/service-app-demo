package com.mobileagent.cucumber;

import com.mobilebank.memory.message.MemoryRecord;
import com.mobilebank.memory.session.MemorySessionManager;
import com.mobilebank.memory.session.MemorySessionState;
import com.mobilebank.memory.session.SessionStateInterface;
import com.mobilebank.memory.compress.BankingCompressionStrategy;
import io.cucumber.java.After;
import io.cucumber.java.Before;
import io.cucumber.java.ParameterType;
import io.cucumber.java.en.And;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;
import org.junit.jupiter.api.Assertions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class MessageCompressionSteps {

    private static final Pattern QUOTED_STRING_PATTERN = Pattern.compile("\"([^\"]*)\"");

    @ParameterType("(?:\"[^\"]*\",?\\s*)*")
    public List<String> messageOrder(String input) {
        List<String> messages = new ArrayList<>();
        Matcher matcher = QUOTED_STRING_PATTERN.matcher(input);
        while (matcher.find()) {
            messages.add(matcher.group(1));
        }
        return messages;
    }

    @Autowired
    private MemorySessionManager<SessionStateInterface> sessionManager;

    @Autowired
    private BankingCompressionStrategy compressionStrategy;

    private String sessionId;
    private MemorySessionState state;
    private List<MemoryRecord> lastCompressedResult;

    private static final AtomicInteger SESSION_COUNTER = new AtomicInteger(0);

    @Before
    public void setUp() {
        sessionId = "compression-test-session-" + SESSION_COUNTER.incrementAndGet();
        state = createNewSession();
        lastCompressedResult = null;
    }

    @After
    public void tearDown() {
        /*
        sessionManager.updateSession(sessionId, s -> {
            if (s instanceof MemorySessionState) {
                ((MemorySessionState) s).getMessageQueue().clear();
            }
        });
        */
    }

    private MemorySessionState createNewSession() {
        MemorySessionState memoryState = new MemorySessionState(sessionId);
        memoryState.setCompressionStrategy(compressionStrategy);
        return memoryState;
    }

    @Given("初始化消息压缩测试会话")
    public void 初始化消息压缩测试会话() {
        sessionId = "compression-test-session-" + SESSION_COUNTER.incrementAndGet();
        state = createNewSession();
        System.out.println("[CompressionTest] 初始化会话: " + sessionId);
    }

    @Given("消息队列中已有:")
    public void 消息队列中已有(List<Map<String, String>> messages) {
        for (Map<String, String> msg : messages) {
            String msgType = msg.get("msg_type");
            String content = msg.get("content");
            String domain = msg.get("domain");
            String agentLevel = msg.get("agent_level");
            String agentId = msg.get("agent_id");

            MemoryRecord record = new MemoryRecord(msgType, content, agentLevel, domain, "test", agentId, LocalDateTime.now());
            record.setSessionId(sessionId);
            record.setUserId("test_user");
            
            state.addMessage(record);
            compressionStrategy.processMessage(record);
        }
        
        compressionStrategy.rebuildFromMessages(state.getMessageQueue(), null);
        System.out.println("[CompressionTest] 已加载 " + messages.size() + " 条消息");
    }

    @When("添加用户消息 {string}, domain={string}, agentLevel={string}, agentId={string}")
    public void 添加用户消息(String content, String domain, String agentLevel, String agentId) {
        MemoryRecord record = new MemoryRecord("user", content, agentLevel, domain, "test", agentId, LocalDateTime.now());
        record.setSessionId(sessionId);
        record.setUserId("test_user");
        
        state.addMessage(record);
        compressionStrategy.processMessage(record);
        System.out.println("[CompressionTest] 添加用户消息: " + content);
    }

    @When("添加 agent 消息 {string}, domain={string}, agentLevel={string}, agentId={string}")
    public void 添加_agent_消息(String content, String domain, String agentLevel, String agentId) {
        MemoryRecord record = new MemoryRecord("agent", content, agentLevel, domain, "test", agentId, LocalDateTime.now());
        record.setSessionId(sessionId);
        record.setUserId("test_user");
        
        state.addMessage(record);
        compressionStrategy.processMessage(record);
        System.out.println("[CompressionTest] 添加 agent 消息: " + content);
    }

    @When("添加 agent_summary {string}, domain={string}, agentLevel={string}, agentId={string}")
    public void 添加_agent_summary(String content, String domain, String agentLevel, String agentId) {
        MemoryRecord record = new MemoryRecord("agent_summary", content, agentLevel, domain, "test", agentId, LocalDateTime.now());
        record.setSessionId(sessionId);
        record.setUserId("test_user");
        
        state.addMessage(record);
        compressionStrategy.processMessage(record);
        System.out.println("[CompressionTest] 添加 agent_summary: " + content);
    }

    @When("L0 层调用 getCompressedMessages\\(null\\)")
    public void L0_层调用_getCompressedMessages_null() {
        lastCompressedResult = state.getCompressedMessages(null);
        System.out.println("[CompressionTest] L0 getCompressedMessages(null) 返回 " + lastCompressedResult.size() + " 条消息");
    }

    @When("L1-control 层调用 getCompressedMessages\\({string}\\)")
    public void L1_control_层调用_getCompressedMessages(String domain) {
        lastCompressedResult = state.getCompressedMessages(domain);
        System.out.println("[CompressionTest] L1-control getCompressedMessages(" + domain + ") 返回 " + lastCompressedResult.size() + " 条消息");
    }

    @When("L1-business 层调用 getCompressedMessages\\({string}\\)")
    public void L1_business_层调用_getCompressedMessages(String domain) {
        lastCompressedResult = state.getCompressedMessages(domain);
        System.out.println("[CompressionTest] L1-business getCompressedMessages(" + domain + ") 返回 " + lastCompressedResult.size() + " 条消息");
    }

    @When("L2 层调用 getCompressedMessages\\({string}\\)")
    public void L2_层调用_getCompressedMessages(String domain) {
        lastCompressedResult = state.getCompressedMessages(domain);
        System.out.println("[CompressionTest] L2 getCompressedMessages(" + domain + ") 返回 " + lastCompressedResult.size() + " 条消息");
    }

    @Then("结果应为空列表")
    public void 结果应为空列表() {
        Assertions.assertTrue(lastCompressedResult.isEmpty(), "结果应为空列表");
    }

    @Then("结果应包含用户消息 {string}")
    public void 结果应包含用户消息(String expectedContent) {
        boolean found = lastCompressedResult.stream()
                .anyMatch(r -> "user".equals(r.getMsgType()) && expectedContent.equals(r.getContent()));
        Assertions.assertTrue(found, "结果应包含用户消息: " + expectedContent);
    }

    @Then("结果应包含 agent 消息 {string}")
    public void 结果应包含_agent_消息(String expectedContent) {
        boolean found = lastCompressedResult.stream()
                .anyMatch(r -> "agent".equals(r.getMsgType()) && expectedContent.equals(r.getContent()));
        Assertions.assertTrue(found, "结果应包含 agent 消息: " + expectedContent);
    }

    @Then("结果应包含 agent_summary {string}")
    public void 结果应包含_agent_summary(String expectedContent) {
        boolean found = lastCompressedResult.stream()
                .anyMatch(r -> "agent_summary".equals(r.getMsgType()) && expectedContent.equals(r.getContent()));
        Assertions.assertTrue(found, "结果应包含 agent_summary: " + expectedContent);
    }

    @Then("结果不应包含 agent 消息")
    public void 结果不应包含_agent_消息() {
        boolean hasAgent = lastCompressedResult.stream()
                .anyMatch(r -> "agent".equals(r.getMsgType()));
        Assertions.assertFalse(hasAgent, "结果不应包含 agent 消息");
    }

    @Then("结果不应包含 {string}")
    public void 结果不应包含(String content) {
        boolean found = lastCompressedResult.stream()
                .anyMatch(r -> content.equals(r.getContent()));
        Assertions.assertFalse(found, "结果不应包含: " + content);
    }

    @Then("消息顺序应为: {messageOrder}")
    public void 消息顺序应为(List<String> expectedMessages) {
        List<String> actualContents = lastCompressedResult.stream()
                .map(MemoryRecord::getContent)
                .collect(Collectors.toList());
        
        Assertions.assertEquals(expectedMessages.size(), actualContents.size(), 
                "消息数量不匹配. 期望: " + expectedMessages.size() + ", 实际: " + actualContents.size());
        
        for (int i = 0; i < expectedMessages.size(); i++) {
            Assertions.assertEquals(expectedMessages.get(i), actualContents.get(i), 
                    "消息顺序不匹配. 位置 " + i + ": 期望 '" + expectedMessages.get(i) + "', 实际 '" + actualContents.get(i) + "'");
        }
    }

    @Then("消息应按时间戳升序排列")
    public void 消息应按时间戳升序排列() {
        LocalDateTime prevTime = null;
        for (MemoryRecord record : lastCompressedResult) {
            if (prevTime != null && record.getTimestamp() != null) {
                Assertions.assertTrue(record.getTimestamp().isAfter(prevTime) || record.getTimestamp().isEqual(prevTime),
                        "消息未按时间戳升序排列");
            }
            prevTime = record.getTimestamp();
        }
    }

    @Then("消息队列应包含 {int} 条用户消息和 {int} 条 agent 消息")
    public void 消息队列应包含条用户消息和条_agent_消息(int expectedUserCount, int expectedAgentCount) {
        List<MemoryRecord> allMessages = state.getMessageQueue();
        
        long userCount = allMessages.stream().filter(r -> "user".equals(r.getMsgType())).count();
        long agentCount = allMessages.stream().filter(r -> "agent".equals(r.getMsgType())).count();
        
        Assertions.assertEquals(expectedUserCount, userCount, "用户消息数量不匹配");
        Assertions.assertEquals(expectedAgentCount, agentCount, "agent 消息数量不匹配");
        
        System.out.println("[CompressionTest] 消息队列统计: user=" + userCount + ", agent=" + agentCount);
    }

    @Then("消息队列应包含 {int} 条用户消息、{int} 条 agent 消息和 {int} 条 agent_summary")
    public void 消息队列应包含条用户消息条_agent_消息和条_agent_summary(int expectedUserCount, int expectedAgentCount, int expectedSummaryCount) {
        List<MemoryRecord> allMessages = state.getMessageQueue();
        
        long userCount = allMessages.stream().filter(r -> "user".equals(r.getMsgType())).count();
        long agentCount = allMessages.stream().filter(r -> "agent".equals(r.getMsgType())).count();
        long summaryCount = allMessages.stream().filter(r -> "agent_summary".equals(r.getMsgType())).count();
        
        Assertions.assertEquals(expectedUserCount, userCount, "用户消息数量不匹配");
        Assertions.assertEquals(expectedAgentCount, agentCount, "agent 消息数量不匹配");
        Assertions.assertEquals(expectedSummaryCount, summaryCount, "agent_summary 消息数量不匹配");
        
        System.out.println("[CompressionTest] 消息队列统计: user=" + userCount + ", agent=" + agentCount + ", agent_summary=" + summaryCount);
    }

    @Then("消息队列应包含 agent_summary {string}")
    public void 消息队列应包含_agent_summary(String expectedContent) {
        List<MemoryRecord> allMessages = state.getMessageQueue();
        boolean found = allMessages.stream()
                .anyMatch(r -> "agent_summary".equals(r.getMsgType()) && expectedContent.equals(r.getContent()));
        Assertions.assertTrue(found, "消息队列应包含 agent_summary: " + expectedContent);
    }
}
