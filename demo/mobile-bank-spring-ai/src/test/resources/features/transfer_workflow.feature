Feature: 转账流程测试
  测试转账子图(TransferGraph)的完整工作流，包括参数提取、追问、执行和取消

  @test @transfer1 @workflow
  Scenario: 完整信息一次性转账
    Given 用户开始一个新会话
    When 用户输入 "给张三转1000元，用途是房租"
    Then 系统响应应包含 "转账成功"
    And 用户消息 "给张三转1000元，用途是房租" 的 domain 应为 "TRANSFER"
    And 数据库中应有 3 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=1, system=0, user=1
    And 热存储消息类型统计应为: assistant=1, agent_summary=1, user=1

  @test @transfer2 @workflow
  Scenario: 缺少收款人，系统追问
    Given 用户开始一个新会话
    When 用户输入 "我要转账"
    Then 系统响应应包含 "请问您要转给谁？"
    And 用户消息 "我要转账" 的 domain 应为 "TRANSFER"
    And 数据库中应有 2 条记录
    And 消息类型统计应为: agent=0, agent_summary=0, assistant=1, system=0, user=1
    And 热存储消息类型统计应为: assistant=1, agent_summary=0, user=1

  @test @transfer3 @workflow
  Scenario: 缺少金额，系统追问
    Given 用户开始一个新会话
    When 用户输入 "转给张三"
    Then 系统响应应包含 "请问您要转多少金额？"
    And 用户消息 "转给张三" 的 domain 应为 "TRANSFER"
    And 数据库中应有 2 条记录
    And 消息类型统计应为: agent=0, agent_summary=0, assistant=1, system=0, user=1
    And 热存储消息类型统计应为: assistant=1, agent_summary=0, user=1

  @test @transfer4 @workflow
  Scenario: 分步转账（先问收款人，再问金额）
    Given 用户开始一个新会话
    When 用户输入 "转账"
    Then 系统响应应包含 "请问您要转给谁？"
    When 用户输入 "李四"
    Then 系统响应应包含 "请问您要转多少金额？"
    When 用户输入 "500"
    Then 系统响应应包含 "转账成功"
    And 数据库中应有 7 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=3, system=0, user=3
    And 热存储消息类型统计应为: assistant=3, agent_summary=1, user=3

  @test @transfer5 @workflow
  Scenario: 转账过程中取消
    Given 用户开始一个新会话
    When 用户输入 "我要转账"
    Then 系统响应应包含 "请问您要转给谁？"
    When 用户输入 "算了"
    Then 系统响应应包含 "已取消"
    And 数据库中应有 5 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=2, system=0, user=2
    And 热存储消息类型统计应为: assistant=2, agent_summary=1, user=2

  @test @transfer6 @workflow
  Scenario: 转账过程中取消（其他关键词）
    Given 用户开始一个新会话
    When 用户输入 "转给王五"
    Then 系统响应应包含 "请问您要转多少金额？"
    When 用户输入 "不转了"
    Then 系统响应应包含 "已取消"
    And 数据库中应有 5 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=2, system=0, user=2
    And 热存储消息类型统计应为: assistant=2, agent_summary=1, user=2

  @test @transfer7 @workflow
  Scenario: 带用途的转账
    Given 用户开始一个新会话
    When 用户输入 "转2000块给赵六"
    Then 系统响应应包含 "转账成功"
    And 数据库中应有 3 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=1, system=0, user=1
    And 热存储消息类型统计应为: assistant=1, agent_summary=1, user=1

  @test @transfer8 @workflow
  Scenario: 万元金额转账
    Given 用户开始一个新会话
    When 用户输入 "给孙七转2万元"
    Then 系统响应应包含 "转账成功"
    And 数据库中应有 3 条记录
    And 消息类型统计应为: agent=0, agent_summary=1, assistant=1, system=0, user=1
    And 热存储消息类型统计应为: assistant=1, agent_summary=1, user=1
