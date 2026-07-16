Feature: 消息折叠功能测试
  测试 getCompressedMessagesByDomain 方法在 L0、L1、L2 层获取的历史消息

  @test @compression @step1
  Scenario: 第一轮 - 用户输入"我要转账"后的各层消息获取
    Given 初始化消息压缩测试会话
    When L0 层调用 getCompressedMessages(null)
    Then 结果应为空列表

    When 添加用户消息 "我要转账", domain="TRANSFER", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果不应包含 agent 消息
    And 消息顺序应为: "我要转账"
    And 消息应按时间戳升序排列
    
    When L1-business 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 消息顺序应为: "我要转账"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 消息顺序应为: "我要转账"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "请提供收款人姓名", domain="TRANSFER", agentLevel="L2", agentId="trans_001"
    Then 消息队列应包含 1 条用户消息和 1 条 agent 消息

  @test @compression @step2
  Scenario: 第二轮 - 用户输入"张三"后的各层消息获取
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
    
    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 消息顺序应为: "我要转账", "请提供收款人姓名"
    And 消息应按时间戳升序排列

    When 添加用户消息 "张三", domain="TRANSFER", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三"
    And 消息应按时间戳升序排列
    
    When L1-business 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "请输入转账金额", domain="TRANSFER", agentLevel="L2", agentId="trans_001"
    Then 消息队列应包含 2 条用户消息和 2 条 agent 消息

  @test @compression @step3
  Scenario: 第三轮 - 用户切换到理财领域后的各层消息获取
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
    
    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额"
    And 消息应按时间戳升序排列

    When 添加用户消息 "算了, 有什么理财产品推荐吗？", domain="WEALTH", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("WEALTH")
    Then 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 消息顺序应为: "算了, 有什么理财产品推荐吗？"
    And 消息应按时间戳升序排列
        
    When L1-business 层调用 getCompressedMessages("WEALTH")
    Then 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 消息顺序应为: "算了, 有什么理财产品推荐吗？"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("WEALTH")
    Then 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 消息顺序应为: "算了, 有什么理财产品推荐吗？"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "请问您的投资风险偏好是？（保守/稳健/进取）", domain="WEALTH", agentLevel="L2", agentId="wealth_001"
    Then 消息队列应包含 3 条用户消息和 3 条 agent 消息

  @test @compression @step4
  Scenario: 第四轮 - 用户输入"保守, 1年"后的理财咨询
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 算了, 有什么理财产品推荐吗？ | WEALTH | L0 | agent_L0_id |
      | agent | 请问您的投资风险偏好是？（保守/稳健/进取） | WEALTH | L2 | wealth_001 |

    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 结果应包含 agent 消息 "请问您的投资风险偏好是？（保守/稳健/进取）"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "算了, 有什么理财产品推荐吗？", "请问您的投资风险偏好是？（保守/稳健/进取）"
    And 消息应按时间戳升序排列

    When 添加用户消息 "保守, 1年", domain="WEALTH", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("WEALTH")
    Then 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 结果应包含用户消息 "保守, 1年"
    And 结果应包含 agent 消息 "请问您的投资风险偏好是？（保守/稳健/进取）"
    And 消息顺序应为: "算了, 有什么理财产品推荐吗？", "请问您的投资风险偏好是？（保守/稳健/进取）", "保守, 1年"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("WEALTH")
    Then 结果应包含用户消息 "算了, 有什么理财产品推荐吗？"
    And 结果应包含用户消息 "保守, 1年"
    And 结果应包含 agent 消息 "请问您的投资风险偏好是？（保守/稳健/进取）"
    And 消息顺序应为: "算了, 有什么理财产品推荐吗？", "请问您的投资风险偏好是？（保守/稳健/进取）", "保守, 1年"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "推荐产品A：年化3.5%...", domain="WEALTH", agentLevel="L2", agentId="wealth_001"
    And 添加 agent_summary "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%", domain="WEALTH", agentLevel="L2", agentId="wealth_001"
    Then 消息队列应包含 4 条用户消息、4 条 agent 消息和 1 条 agent_summary

  @test @compression @step5
  Scenario: 第五轮 - 用户继续转账后的消息折叠验证
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 算了, 有什么理财产品推荐吗？ | WEALTH | L0 | agent_L0_id |
      | agent | 请问您的投资风险偏好是？（保守/稳健/进取） | WEALTH | L2 | wealth_001 |
      | user | 保守, 1年 | WEALTH | L0 | agent_L0_id |
      | agent | 推荐产品A：年化3.5%... | WEALTH | L2 | wealth_001 |
      | agent_summary | 用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5% | WEALTH | L2 | wealth_001 |
    
    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含 agent_summary "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%"
    And 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%"
    And 消息应按时间戳升序排列


    When 添加用户消息 "继续刚才的转账", domain="TRANSFER", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "继续刚才的转账"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 结果不应包含 "算了, 有什么理财产品推荐吗？"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "继续刚才的转账"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "继续刚才的转账"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "继续刚才的转账"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "请输入转账金额", domain="TRANSFER", agentLevel="L2", agentId="trans_001"
    Then 消息队列应包含 5 条用户消息、5 条 agent 消息和 1 条 agent_summary

  @test @compression @step6
  Scenario: 第六轮 - 用户输入"100元"完成转账
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 算了, 有什么理财产品推荐吗？ | WEALTH | L0 | agent_L0_id |
      | agent | 请问您的投资风险偏好是？（保守/稳健/进取） | WEALTH | L2 | wealth_001 |
      | user | 保守, 1年 | WEALTH | L0 | agent_L0_id |
      | agent | 推荐产品A：年化3.5%... | WEALTH | L2 | wealth_001 |
      | agent_summary | 用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5% | WEALTH | L2 | wealth_001 |
      | user | 继续刚才的转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |

    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含 agent_summary "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%"
    And 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "继续刚才的转账"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%","继续刚才的转账","请输入转账金额"
    And 消息应按时间戳升序排列

    When 添加用户消息 "100元", domain="TRANSFER", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "继续刚才的转账"
    And 结果应包含用户消息 "100元"
    And 结果应包含 agent 消息 "请提供收款人姓名"
    And 结果应包含 agent 消息 "请输入转账金额"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "继续刚才的转账", "请输入转账金额", "100元"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "我要转账"
    And 结果应包含用户消息 "张三"
    And 结果应包含用户消息 "继续刚才的转账"
    And 结果应包含用户消息 "100元"
    And 消息顺序应为: "我要转账", "请提供收款人姓名", "张三", "请输入转账金额", "继续刚才的转账", "请输入转账金额", "100元"
    And 消息应按时间戳升序排列
    
    When 添加 agent 消息 "转账成功, 交易号TXN123", domain="TRANSFER", agentLevel="L2", agentId="trans_001"
    And 添加 agent_summary "向张三转账100元成功", domain="TRANSFER", agentLevel="L2", agentId="trans_001"
    Then 消息队列应包含 agent_summary "向张三转账100元成功"

  @test @compression @step7
  Scenario: 第七轮 - 用户再次转账"再转500"
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 算了, 有什么理财产品推荐吗？ | WEALTH | L0 | agent_L0_id |
      | agent | 请问您的投资风险偏好是？（保守/稳健/进取） | WEALTH | L2 | wealth_001 |
      | user | 保守, 1年 | WEALTH | L0 | agent_L0_id |
      | agent | 推荐产品A：年化3.5%... | WEALTH | L2 | wealth_001 |
      | agent_summary | 用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5% | WEALTH | L2 | wealth_001 |
      | user | 继续刚才的转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 100元 | TRANSFER | L0 | agent_L0_id |
      | agent | 转账成功, 交易号TXN123 | TRANSFER | L2 | trans_001 |
      | agent_summary | 向张三转账100元成功 | TRANSFER | L2 | trans_001 |

    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含 agent_summary "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%"
    And 结果应包含 agent_summary "向张三转账100元成功"
    And 消息顺序应为: "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%", "向张三转账100元成功"
    And 消息应按时间戳升序排列
    
    When 添加用户消息 "再转500", domain="TRANSFER", agentLevel="L0", agentId="agent_L0_id"
    And L1-control 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含 agent_summary "向张三转账100元成功"
    And 结果应包含用户消息 "再转500"
    And 消息顺序应为: "向张三转账100元成功", "再转500"
    And 消息应按时间戳升序排列
    
    When L2 层调用 getCompressedMessages("TRANSFER")
    Then 结果应包含用户消息 "再转500"
    And 消息顺序应为: "向张三转账100元成功", "再转500"
    And 消息应按时间戳升序排列

    When 添加 agent 消息 "转账成功, 交易号TXN456", domain="TRANSFER", agentLevel="L2", agentId="trans_002"
    And 添加 agent_summary "向张三转账500元成功", domain="TRANSFER", agentLevel="L2", agentId="trans_002"
    Then 消息队列应包含 agent_summary "向张三转账500元成功"

  @test @compression @final
  Scenario: 完整流程后的消息折叠最终状态
    Given 初始化消息压缩测试会话
    And 消息队列中已有:
      | msg_type | content | domain | agent_level | agent_id |
      | user | 我要转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请提供收款人姓名 | TRANSFER | L2 | trans_001 |
      | user | 张三 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 算了, 有什么理财产品推荐吗？ | WEALTH | L0 | agent_L0_id |
      | agent | 请问您的投资风险偏好是？（保守/稳健/进取） | WEALTH | L2 | wealth_001 |
      | user | 保守, 1年 | WEALTH | L0 | agent_L0_id |
      | agent | 推荐产品A：年化3.5%... | WEALTH | L2 | wealth_001 |
      | agent_summary | 用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5% | WEALTH | L2 | wealth_001 |
      | user | 继续刚才的转账 | TRANSFER | L0 | agent_L0_id |
      | agent | 请输入转账金额 | TRANSFER | L2 | trans_001 |
      | user | 100元 | TRANSFER | L0 | agent_L0_id |
      | agent | 转账成功, 交易号TXN123 | TRANSFER | L2 | trans_001 |
      | agent_summary | 向张三转账100元成功 | TRANSFER | L2 | trans_001 |
      | user | 再转500 | TRANSFER | L0 | agent_L0_id |
      | agent | 转账成功, 交易号TXN456 | TRANSFER | L2 | trans_002 |
      | agent_summary | 向张三转账500元成功 | TRANSFER | L2 | trans_002 |
    
    When L0 层调用 getCompressedMessages(null)
    Then 结果应包含 agent_summary "向张三转账100元成功"
    And 结果应包含 agent_summary "向张三转账500元成功"
    And 结果应包含 agent_summary "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%"
    And 消息顺序应为: "用户咨询稳健理财, 风险偏好保守, 期限1年, 推荐产品A年化3.5%", "向张三转账100元成功", "向张三转账500元成功"
    And 消息应按时间戳升序排列

