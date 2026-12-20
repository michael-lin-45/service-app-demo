# Spring AI 手机银行

本目录是 Maven 模块与本地开发工作目录。仓库根的 mvnw 和 mvnw.cmd 会转入此处，所有相对参数均从模块解析。外部调用可传入包装器的绝对路径。直接使用 Maven 时须明确指定此处的 pom.xml。pom_feature_memory.xml 仅供追溯早期实验，不参与构建。

在本目录使用 PowerShell 7 和 JDK 17。首次在独立 Maven 仓构建时先安装同目录的记忆组件。

~~~powershell
./mvnw.cmd -f mobile-bank-memory-starter/pom.xml clean install
./mvnw.cmd clean package
~~~

默认生成 target/mobile-ai-demo-0.0.1-SNAPSHOT.jar。传入 -Dobservability.build.dir=<绝对目录> 可以单独指定输出。运行或冻结前复制制品并校验摘要，勿从旧根 target 或历史缓存取包。

路由来自 config/bank-routing-registry.yml，技能位于 skills/。按 config/application-local.example.yml 配置本地角色，受控文件不入库。旧工作树的私有文件不会随 Git 迁移。可用标准栈 -AgentLocalConfig 显式引用已有文件，或在本模块自行配置。模型参数由 application.yml 和本地角色文件决定。仓内共享脚本和 native-turn-cohort 保留在仓库层，开发时 APP_PROJECT_ROOT 指向仓库根，独立套件中指向含 scripts 和 skills 的运行目录。

打包及联调见 [部署入口](../../scripts/deploy/demo-mobile-bank/README.md)。平台后端、平台 UI 的构建与本模块分开。
