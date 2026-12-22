# service-app-demo

默认开发分支为 `develop`，`main` 保留稳定版本。从最新的 `develop` 创建功能分支，完成验证后向本仓 `develop` 提交 PR。配套仓为 [ai-observability](https://github.com/michael-lin-45/ai-observability)。跨仓改动请互链 PR 并注明验证过的两端提交。原 Demo 和 UI 仓仅供历史参考与回退。

本仓维护 [Spring AI](demo/mobile-bank-spring-ai/pom.xml)、[Jiuwen Java（Workflow Bank）](demo/mobile-bank-jiuwen-java/adapter/pom.xml)、[手机银行 UI](demo/mobile-bank-ui/package.json)、[LangChain 商城](demo/credit-mall-langchain/README.md)和 [Dify 商城](demo/credit-mall-dify/README.md)。

## Jiuwen Java 与 Workflow Bank

打包模式 `jiuwen` 启动 [Workflow Bank](demo/mobile-bank-jiuwen-java/adapter/README.md)，交付文件为 `workflow-bank.jar`。`dual` 同时提供它和 Spring AI。Workflow Bank 是银行应用，底层使用 [OpenJiuwen Core、Runtime、Solution 与银行补丁](demo/mobile-bank-jiuwen-java/adapter/owned-sdk/wp7/README.md)。核对 Maven 测试时分别看 `genai-metrics`、`business-result` 和 `workflow-bank` 三个模块。早期 Root 服务与 FAST 兼容验收另计。

[部署和凭据说明](scripts/deploy/demo-mobile-bank/README.md#首次安装的-demo)列出银行独立启动和接入可观测平台所需的配置。银行进程不使用可观测 UI 管理员密码。

## 独立验证

使用 JDK 17、Maven、Node 和 Python 3.11+。先执行 `python scripts/split/contract.py bank` 与 `python test/split/suite.py check`。用 `python test/split/suite.py run A-langchain` 和 `A-dify` 分项运行商城套件。系统凭据与私有模型配置由执行环境提供。

1. 按 [WP-7 锁](demo/mobile-bank-jiuwen-java/adapter/owned-sdk/wp7/sources.json)及同目录 build.py 重建三套 SDK 与银行补丁。在独立 Maven 缓存构建 adapter，使用 verify.py 比对工作流整包和回执。
2. 在 Spring 模块下先安装 mobile-bank-memory-starter，再打包主应用。使用 scripts/wealth/db/init_db.py 生成新账户库，使用 scripts/wealth/seed_demo_product_catalog_candidate.py 生成测试候选库。显式传入 shared.catalog.candidate.path。数据库与运行密钥不入库。
3. UI 目录执行 `npm ci`、`npm run test` 与 `npm run build`。[打包脚本](scripts/deploy/demo-mobile-bank/build-bank-demo-bundle.ps1)分别选择 spring、jiuwen、dual。每次使用新输出目录。
4. 联合合同和用例主索引由 ai-observability 的 scripts/split/README.md 与 test/split/cases.tsv 维护。只有联合任务设置 OBS_CONTRACT_ROOT 并启用 platform-contract。独立 CI 不读取平台目录。
5. 上游 HTTPS 测试使用本地一次性夹具。先运行 test-compile，再执行 `python scripts/split/local_tls_fixture.py`，随后运行测试。clean 后需重新生成。

## 历史来源

main 以主仓 6d06481 的已验收内容为准。分支 history/ui-dev-obs 保存过滤后的独立 UI 来源，仅供追溯。迁入锚点依次为 82a25a6 / a69aa6d、9a34b08 / ceff466、9e84b7e / 76906f2。末次对照的 README 有分叉，保留主树版本。外部规则不覆盖本仓生成源。两段历史没有虚构合并提交。

本地分仓未切换团队入口。旧文内原仓证据、历史程序与数据库仅按冻结版本追溯。禁止从旧工作树回捞缺件。
