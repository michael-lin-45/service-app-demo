# 外包70旧工作区复用核对（1103）

用户最新要求：可以复用旧工作区就不新建。本件只核查并更新任务安排，未运行开发/测试/依赖安装，未创建worktree、切分支、reset、stash、提交旧外包dirty或操作进程/数据。

## 结论

W/S/U现有三处均为linked worktree且非submodule，直接复用已有隔离，不再新建三个目录。它们对应三个Git仓库，文件夹可以复用，但不能在一个仓库分支里替代另两个仓库。R当前只需只读核源，不预备第四个外包工作树；M36真正进入独立测试修改单元再评估需要。

旧文件夹已存在，不等于新70包基线已准备。当前情况：

| 树 | 现有目录 | 现核分支/HEAD | dirty |
| --- | --- | --- | --- |
| W | D:/GitHub/worktrees/mobile-ai-bank-demo-observation-1102 | codex/jiuwen-observation-closure-1102；f393fc46b7a6190b204c0c3d0b89391b4e0760c1 | 两份进度/移交文档未提交 |
| S | D:/GitHub/closures/r37-observation-solution-1102 | codex/jiuwen-observation-solution-1102；b48a90a3db4e42fe12953ab52b08f64dc2dbb210 | clean |
| U | D:/GitHub/worktrees/mobile-ai-bank-ui-observation-1102 | codex/jiuwen-observation-ui-1102；e1b446f16f986e99fa7053ee29c4adebf32e116a | clean |

W两文档是《剩余半量独立模块移交提示词-1102》《半量包-P06-P07-专项进度-1102》。本轮未代原作者提交、stash、清除或携入新包。运行引用仍须在实际切换前核完整归属；只看命令行路径或端口快照不能宣称没有引用。

## 新包准备方式

保留以上旧分支交付。先真实备份文档/diff并锁SHA，由拥有改动者处理其旧分支工作；明确归属和运行引用后，在同一目录建立新的70包分支，切至集成后的W0d3b5f9、S0ce0e55、Ua62187c源锁。禁止reset旧分支、覆盖dirty或直接沿旧基线继续。

新分支分别为codex/jiuwen-closure70-1103、codex/jiuwen-closure70-solution-1103、codex/jiuwen-closure70-ui-1103；完整SHA和步骤见更新后的外包启动提示词。新分支不是新worktree。本轮只写准备安排，没有执行切换，也不宣称新包已就绪。

旧依赖/报告/原件保留。新包需要独立可写缓存与run输出时放旧缓存父目录下closure70-1103子区，不原地升级旧107闭包；现有UI依赖先核lock/版本/路径，可复用就不重装。目录复用不降低资源和原生准出门。

## 边界与唯一下一步

模块70/30分工、已接收源码及135停点均不改变；源码/组件/原生/正式案状态不变。此次任务资源安排取代前次四条worktree add建议；旧审查报告和preparation-receipt.json保留历史事实，不改写成已准备。

下一步：新外包任务按更新后的提示词在旧W/S/U完成保全和分支/基线准备，确认实际资源后再进入原约定第一单元。本轮不代其启动施工。
