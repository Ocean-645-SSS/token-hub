# TokenHub 面试逻辑复盘

基于提交 `a3b7942` 的源码审查，已补录后续修复。面试优先练三个问题：套餐下架后已付款订单怎么履约、调用幂等键如何绑定请求、预冻结额度能否约束最终扣费。订单超时和 Outbox 用来应对并发追问。

## 项目定位

TokenHub 把套餐交易、秒杀、异步发放和模型用量结算放在一个 Spring Boot 服务里。问题背景是订单、消息和上游调用各自有独立的失败边界，局部事务只能覆盖其中一部分。

## 核心亮点与技术深度

### 1. 套餐变更曾影响历史订单的履约结果

修复更新：新普通单在创建时快照模型，秒杀在持久化受理时快照模型、价格和 Token 数量。发放已改为读订单快照。以下保留原问题用于面试复盘。

- **修复前源码依据**　普通订单快照了价格和 Token 数量，履约时 `TokenGrantHandler` 仍通过 `findById` 读取当前套餐，且该查询要求套餐有效。下架发生在发放查询之前时，发放抛错，事务回滚，已支付订单无法靠同样的重试完成。若管理员在发放前修改模型，原订单的 Token 数量会发到新模型钱包。[OrderService.java](../src/main/java/com/tokenhub/service/OrderService.java#L27) · [TokenGrantHandler.java](../src/main/java/com/tokenhub/service/TokenGrantHandler.java#L23) · [TokenPackageMapper.java](../src/main/java/com/tokenhub/mapper/TokenPackageMapper.java#L13)
- **面试追问**　“这里用了订单快照，为什么下架还能影响已支付订单？”
- **面试话术**　“当前快照覆盖了价格和数量，但模型归属仍受目录影响。我的技术方案是给普通和秒杀订单都落不可变的模型快照，履约只依赖订单数据。收益是下架只影响新销售，已成交的权益仍按下单时约定发放。存量订单要按可靠历史证据回填。”

### 2. 模型调用的幂等键缺少请求体绑定

- **源码依据**　`model_request.request_id` 全局唯一，重放只比较 API Key ID 和上次请求状态。同一 Key 的两次不同合法请求复用同一个幂等键，会返回第一次的成功结果。不同 API Key 使用相同键也会冲突。普通购买已对同键异套餐返回冲突，可以拿来做项目内对照。[ChatCompletionService.java](../src/main/java/com/tokenhub/service/ChatCompletionService.java#L58) · [ChatCompletionService.java](../src/main/java/com/tokenhub/service/ChatCompletionService.java#L181) · [tokenhub.sql](../src/main/resources/db/tokenhub.sql#L77) · [NormalOrderPurchaseService.java](../src/main/java/com/tokenhub/service/NormalOrderPurchaseService.java#L36)
- **面试追问**　“客户端重试时改了 prompt，你怎么知道还是同一笔调用？”
- **面试话术**　“当前能防止同键重复发起上游请求，但不能验证重试语义相同。我会把客户端幂等键限定在 API Key 命名空间内，保存规范化请求的摘要。同键同请求返回原结果，同键异请求返回冲突。内部请求 ID 继续独立用于账本去重和追踪。”

### 3. 预冻结的输出上限和真实结算

- **修复结果**　同一有效输出上限用于预冻结估算和每次上游调用。未传 `max_tokens` 时使用网关配置。信用额度约束准入，实际用量继续全额结算，消费流水记录新增信用欠额。余额不足会阻止对应钱包的后续准入。[ChatCompletionService.java](../src/main/java/com/tokenhub/service/ChatCompletionService.java) · [TokenReservationService.java](../src/main/java/com/tokenhub/service/TokenReservationService.java)
- **面试追问**　“钱包加行锁了，为什么还会出现超额？”
- **面试话术**　“行锁保护并发余额更新。输入用量仍是估算，实际量可能使钱包跌破信用下限。我会记清实际成本和新增欠额，并让后续调用重新通过额度检查。”

### 4. 支付截止由数据库时间判断

- **修复结果**　普通和秒杀订单建单后有 15 分钟支付窗口。支付和超时都用数据库时间与 `pay_deadline_at` 做条件更新。延迟消息仍触发检查，定时任务关闭漏掉或积压的超期订单。[OrderMapper.java](../src/main/java/com/tokenhub/mapper/OrderMapper.java) · [OrderRecoveryJob.java](../src/main/java/com/tokenhub/service/OrderRecoveryJob.java)
- **面试追问**　“MQ 堆积了一小时，超时订单还能付吗？”
- **面试话术**　“即使还是 WAIT_PAY，截止后的支付更新也匹配不到。延迟消息和定时补扫负责推进关单和回补。”

### 5. 库存回补与 Outbox 发送分别记录

- **修复结果**　发布端按 claim 和 Broker confirm 更新回补消息状态。回补事务记录订单的 `stock_released_at`，并与库存增加一起提交。秒杀继续用预占状态保护库存账本。定时任务补齐已取消但尚未释放库存的订单。[OrderService.java](../src/main/java/com/tokenhub/service/OrderService.java#L46) · [SeckillReservationService.java](../src/main/java/com/tokenhub/service/SeckillReservationService.java) · [OrderRecoveryJob.java](../src/main/java/com/tokenhub/service/OrderRecoveryJob.java)
- **面试追问**　“Broker 已经 ACK，能说明库存加回去了吗？”
- **面试话术**　“Broker ACK 确认投递。库存是否回补看订单释放记录，重复消息与补扫复用同一事务入口。”

## 开发复盘与简历段落

- **秒杀库存以 MySQL 为准。** Redis Lua 做入口预扣，可恢复的预占记录、最终库存扣减和建单 Outbox 在 MySQL 同事务提交后才返回 `QUEUING`。Redis 快照可短时偏高或偏低，MySQL 条件扣减兜底。代价是热点活动库存行仍有锁竞争。已有面试急救稿开场将额度冻结也归给 Redis Lua，面试时应讲成 MySQL 钱包行锁与事务。[秒杀恢复设计](seckill-recovery.md#L5) · [面试急救稿](token-hub面试急救.md#L33)
- **上游结果未知仍有成本敞口。** `BILLING_UNKNOWN` 释放本地冻结并记录未知状态，原键重放返回未知。现有清理任务只扫描超期的 `PROCESSING`，未看到把未知记录自动对账并收敛的处理。面试可以讲保留上游请求标识、接入用量对账、对补记账做幂等，按后续方案表述。[ChatCompletionService.java](../src/main/java/com/tokenhub/service/ChatCompletionService.java#L88) · [TokenReservationService.java](../src/main/java/com/tokenhub/service/TokenReservationService.java#L54) · [FrozenReservationCleanupJob.java](../src/main/java/com/tokenhub/service/FrozenReservationCleanupJob.java#L23)
- **项目意义与简历表述**　通过 MySQL 钱包事务将模型请求状态、钱包余额和消费流水一并提交，按上游 usage 结算，用请求唯一约束和条件更新防止同一笔请求重复扣费。通过 Redis Lua 限制秒杀入口流量，并将可恢复预占、库存账本与建单事件持久化。

## 待补充信息与证据自检

结论来自源码、SQL、配置和已有设计。以上故障影响按触发条件推导，生产发生情况、当前吞吐、真实资损和个人贡献范围待补充。旧秒杀压测的架构与当前 MySQL 可恢复预占实现有差异，面试引用时应交代对应版本。
