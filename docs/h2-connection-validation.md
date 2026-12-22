# H2 连接校验误停库：首版设计与复现

2026-12-17，基线 v3.7.2，对照 v3.7.x 的 69c1c25。本文待评审，未改变运行行为。

## 证据能说明什么

现场记录显示一次 DBCP 归还校验经 getTransactionIsolation 进入 Any 并停库。27 次下线不能全部归因于此。15:01 的 50200 与 90067 没有完整分支提交证据，不能假定全部回滚，也不能据此选出正确副本。

JDK 8 下，在仓库根目录执行下列命令。需要本地 Maven 已有 3.7.2 正式 JAR 和 Gradle 离线依赖。独立任务不参与日常 test，也不改发布构建。

```powershell
.\gradlew.bat --offline -I src/test/repro/repro.gradle h2ValidationRepro
```

两个进程分别从 Maven 3.7.2 JAR 和当前 main 编译目录加载策略，各 4 项复现成功。使用真实策略、负载均衡、SQLExceptionFactory、H2Dialect，模拟 JDBC 对象和集群停用回调。通过表示观察到了旧缺陷。没有启动 DBCP、实库或成员通信，不能由此推断真实切主次数。

| JDBC 操作 | 注入 | 观察结果 |
|---|---|---|
| getTransactionIsolation / Any | A 抛 90067 | 停 A，转读 B 并返回成功 |
| isValid / Next → One | A 抛 90067 | 停 A，再选 B 返回 true。此用例只验证抛异常路径，不代表驱动必然抛错 |
| setQueryTimeout / Existing → Many | B 抛 90067 | 删除失败结果，停 B，仅返回 A 的成功 |
| 同上 | B 抛 90007 | 方言判定非数据库故障，后续混合结果比较仍停 B |

## 第一版只解决能证明安全的连接校验

1. 在 ConnectionInvocationHandler、AbstractStatementInvocationHandler 选择策略时按 JDBC 的精确 Method 签名分流，仅限 H2。共用校验策略，不修改通用 Any、One、Many 的写入裁决。只检查已经存在的物理对象，不调用可能创建、回放或停库的 AbstractProxyFactory.get。已有代理缺分支、无法取得稳定快照时不得返回校验成功。不要根据 DBCP 类名或调用栈分流。
2. 候选操作只有 Connection.getTransactionIsolation()、Connection.isValid(int)、Statement.setQueryTimeout(int)。前两者不能用另一个库的成功掩盖失败，isValid 的 false 也表示校验失败。属性读取保留原返回值语义，不为普通 getter 新增全库 SQL。超时设置保留原有分支调用和成功后的设置记录。不能把 prepareStatement、executeQuery、任意 SQL、事务结束或 XA 纳入该白名单。
3. 必须先证明连接处于空闲安全边界。首个可证明的子集是新建、确认自动提交、尚未执行 SQL、没有原生对象逸出、关联事务、打开结果集或并发调用的逻辑连接。连接和子代理共用状态，校验与新执行互斥，先标记风险再进入执行。已使用的连接仅在能证明所有分支执行已结束、无未决写入、事务结局已确认时恢复资格。异常结束不得重置风险。LocalTransactionContext 在 finally 路径释放事务标识，transactionId 为空、单次 getAutoCommit 或 isReadOnly 均不足以证明安全。不能证明时保留严格路径，明确统计未覆盖的借还校验场景。
4. 已证明安全后，检查完整 SQLException 链和 cause，防循环。90067、08 类或超时只作线索，混入损坏、提交不明或其他未知异常不得降级。90007 只有明确定位到单个已关闭 Statement 且父连接健康才只废弃该对象。连接级失败先原子标记整个逻辑连接不可用，子代理拒绝新操作，isValid 返回 false，属性访问及设置抛保留原因的 SQLException。允许幂等 close 和必要的资源清理。不能只删除一侧映射，也不能仅抛异常后让旧代理再次执行。无透明重连、重试 SQL 或补提交。
5. 连接异常只上报目标库，不触发全局停库传播。DatabaseClusterImpl.isAlive 使用目标库直连，但连接建立不天然有界，正在同步也会返回 false。FailureDetectionTask 依赖配置、主角色和活动库数量。接入前验证部署确有调度及连接超时保障。不能将未调度、同步中、排队或旧结果计作失败。没有可靠复核条件时不得开启宽松路径。
6. 仅连接疑似状态按目标库合并，在现有检测轮中复核，连续两次真实新连接失败才交原停库流程。应用结果前复核活动代次、角色及同步状态，摘除再加入后作废旧结果。成功只清疑似状态。独立的恢复资格丧失、数据库损坏和分支不一致仍立即走原保护，不受两轮门槛影响。最后一个库或全失败不得报告校验成功。不修改选主、恢复记录、激活条件、超时或混跑协议。

## 实施门槛

先用实际 JDBC 代理和 DBCP2 补红测。验证借出和归还时的校验 SQL、isValid 抛错及返回 false、已关闭 Statement、坏连接被销毁、子代理无法复用、新借连接双写一次。特别验证 getTransactionIsolation 也会在业务查询策略选择期间调用。无法证明旧池连接已经收口时，不能把新连接用例通过当成归还路径修好。

负向覆盖并发写、非自动提交、批量部分成功、50200、提交响应丢失、回滚失败、混合异常链、重启和过期探测。保持原有保护；若原路径本身不能证明安全，单列阻断，不能宣称已解决未知提交。按节点、目标库、操作、事务标识、分支结果、错误码、复核和传播结果限频记录，不写 SQL 参数或凭据。

最后在隔离双机复核 3.6.x 混跑、真实 Manager FRB 与小文件并发、断开空闲连接、真停库及恢复。对齐连接淘汰、停库、角色和 VIP 时间线，双端逐笔核对已确认写入，超时单列未知。首版不调整 FRB 调度，不删除 H2 90067 判定。
