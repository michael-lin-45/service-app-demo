Feature: 跨领域切换流程测试
  测试用户在转账过程中切换到理财咨询，然后返回继续转账的完整流程

  @test @cross-domain @integration @transfer @wealth
  Scenario: 转账→理财咨询→继续转账→再次转账
    Given 用户开始一个新会话

    When 用户输入 "我要转账"
    Then 系统响应应包含 "请问您要转给谁？"
    And 用户消息 "我要转账" 的 domain 应为 "TRANSFER"
    And 热存储应有 2 条记录
    And 热存储消息类型统计应为: assistant=1, agent_summary=0, user=1
    And 冷存储应有 2 条记录
    And 冷存储消息类型统计为: user=1, assistant=1, system=0, agent=0, agent_summary=0

    When 用户输入 "张三"
    Then 系统响应应包含 "请问您要转多少金额？"
    And 用户消息 "张三" 的 domain 应为 "TRANSFER"
    And 热存储应有 4 条记录
    And 热存储消息类型统计应为: assistant=2, agent_summary=0, user=2
    And 冷存储应有 4 条记录
    And 冷存储消息类型统计为: user=2, assistant=2, system=0, agent=0, agent_summary=0

    When 用户输入 "有什么稳健的理财产品推荐吗？"
    Then 系统响应应包含 "请问您关注哪个领域的理财？"
    And 用户消息 "有什么稳健的理财产品推荐吗？" 的 domain 应为 "WEALTH_CONSULT"
    And 热存储应有 6 条记录
    And 热存储消息类型统计应为: assistant=3, agent_summary=0, user=3
    And 冷存储应有 6 条记录
    And 冷存储消息类型统计为: user=3, assistant=3, system=0, agent=0, agent_summary=0

    When 用户输入 "全部"
    Then 系统响应应包含 "稳利宝稳健版"
    And 用户消息 "全部" 的 domain 应为 "WEALTH_CONSULT"
    And 热存储应有 9 条记录
    And 热存储消息类型统计应为: assistant=4, agent_summary=1, user=4
    And 冷存储应有 9 条记录
    And 冷存储消息类型统计为: user=4, assistant=4, system=0, agent=0, agent_summary=1

    When 用户输入 "继续刚才的转账"
    Then 系统响应应包含 "请问您要转多少金额？"
    And 用户消息 "继续刚才的转账" 的 domain 应为 "TRANSFER"
    And 热存储应有 11 条记录
    And 热存储消息类型统计应为: assistant=5, agent_summary=1, user=5
    And 冷存储应有 11 条记录
    And 冷存储消息类型统计为: user=5, assistant=5, system=0, agent=0, agent_summary=1

    When 用户输入 "100元"
    Then 系统响应应包含 "转账成功"
    And 用户消息 "100元" 的 domain 应为 "TRANSFER"
    And 热存储应有 14 条记录
    And 热存储消息类型统计应为: assistant=6, agent_summary=2, user=6
    And 冷存储应有 14 条记录
    And 冷存储消息类型统计为: user=6, assistant=6, system=0, agent=0, agent_summary=2

    When 用户输入 "再给张三转500"
    Then 系统响应应包含 "转账成功"
    And 用户消息 "再给张三转500" 的 domain 应为 "TRANSFER"
    And 热存储应有 17 条记录
    And 热存储消息类型统计应为: assistant=7, agent_summary=3, user=7
    And 冷存储应有 17 条记录
    And 冷存储消息类型统计为: user=7, assistant=7, system=0, agent=0, agent_summary=3
    
    Then 打印数据库中所有记录