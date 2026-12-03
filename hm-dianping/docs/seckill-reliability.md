# 秒杀 P0 / P1 改造与上线说明

> 本文记录可靠性基线。当前秒杀入口的限流设计、复现步骤和验证数据见[网关限流实测](gateway-rate-limit.md)。

本次保留 Redis Lua 预扣、Redis Stream 异步落库、MySQL 条件扣减。订单写入不再依赖 Redisson 用户锁。Redis 服务使用单节点或 Sentinel；本版本的多 key 脚本没有进行 Cluster 分槽改造。

## 已落实的保证

- `OrderTransactionService` 的 public 方法通过独立 Spring Bean 调用。订单、数据库库存、请求结果在同一个 InnoDB 事务中提交，异常整体回滚。
- 订单主键处理同一订单重放，`uk_user_voucher(user_id,voucher_id)` 兜底一人一券一单。
- 读写和 ACK 统一使用 `stream.orders.v2` / `orders-v2`。数据库提交成功后才 ACK；Redis 同步即使失败，也保留在数据库待同步记录中。
- 每个消费者使用独立 UUID。启动幂等建组，定时通过 `XPENDING + XCLAIM` 接管失联消费者；兼容 Redis 5 的命令集合。回收时间必须大于正常处理耗时，重复接管仍由数据库幂等保护。
- 可重试异常使用有上限的指数退避，按请求累计重试次数；最终失败写入数据库后再进入异常 Stream。数据库本身不可用时不 ACK、不返库存。
- 格式错误或身份不匹配的消息先可靠写入 `stream.orders.v2.dead`，再在同一 Lua 中 ACK。排查时保留源消息 ID、载荷和原因。
- Lua 记录订单预约及待处理索引，校验库存、活动时间、活动状态和 key 类型。请求超时重试返回相同订单号。
- 定时扫描预约，重投长时间未完成请求；数据库终态阻止失败、取消后的迟到消息重新建单。
- 取消和支付确认争抢相同请求行，条件更新订单状态。只有未支付订单能取消和返还库存。数据库返还与取消状态一起提交，Redis 回补有一次性标记。
- 库存对账检查 `initial_stock = MySQL stock + 未取消订单数`，并报告超过五分钟未完成的结果同步；不把 MySQL 库存直接覆盖到 Redis。

## 事务和数据结构

`tb_seckill_request` 以订单 ID 为主键，保存身份、受理时间、处理状态及 `redis_synced`。它同时是幂等记录和结果同步 outbox。消费、失败终结、取消和支付确认都先锁住这行。首次消费插入的记录也属于下单事务，建单失败时一并回滚。

请求状态为 `PROCESSING → SUCCESS / FAILED / CANCELLED`，成功建单后可因取消转为 `CANCELLED`。`SUCCESS` 表示订单已建成，不表示已付款；付款情况看订单 `status`。

`tb_seckill_publish` 在新增优惠券的同一事务中写入。后台任务只发布已提交的数据。Redis 初始化重试不会重置已有库存。若活动元数据存在但库存丢失，拒绝重新初始化并记录错误。

发布状态取新增优惠券的 `status`：空值或 1 为 ACTIVE，其余为 INACTIVE。活动开始/结束时间由配置时区转为 epoch 毫秒，受理校验使用 Redis TIME。活动结束后，已合法受理的订单仍可落库，但不得超过请求的支付超时期限。

支付超时默认从受理时刻开始计 15 分钟。取消后保留购买资格标记，沿用“每人每券只下一单”的规则；最终建单失败并完成回补后允许重新尝试。

## 数据库迁移

**代码修改不等于现有数据库已经迁移。本项目未配置 Flyway，脚本不会自动执行。**

1. 停止旧版本秒杀入口和消费者。备份业务表以及旧 Redis 库存、资格和 `stream.orders` 数据。
2. 结清旧 `stream.orders` 的未处理、Pending 消息及历史库存差异。旧版存在 ACK 名称错误、扣库存与建单不在同一事务的问题，不能只把队列清空。
3. 执行 `src/main/resources/db/migration/V2__reliable_seckill.sql`。先确认脚本开头的重复订单查询没有返回记录；若有，按业务核对后处理，不能任意删除。不要使用忽略 SQL 错误的执行选项。
4. 脚本给已有订单表增加联合唯一索引，并新增两张表；不删除现有表或订单。唯一索引 ALTER 只执行一次。重新建库时，在原 `hmdp.sql` 之后同样执行此迁移。
5. 启动新版本。启动检查会在迁移缺失时失败，防止无唯一约束运行。通过现有新增秒杀券接口创建新活动，发布任务通常在下一轮维护时初始化 Redis。

新版使用 `seckill:v2:*` 和 `stream.orders.v2`，不读取旧消息，避免把缺少预约记录的旧消息直接当新订单处理。已有活动不自动重置或复制库存；推荐结清旧活动后创建新活动 ID。若必须延续旧活动，需要先暂停流量，核准剩余库存、已售订单和未完成预约，再专项迁移购买资格及库存账本。

不要在新旧消费者同时运行时迁移，也不要重新执行原始 `hmdp.sql` 来升级已有数据库（该文件用于初始化新库）。

## 接口变化

`POST /voucher-order/seckill/{voucherId}` 的 `data` 从单个数字订单号改为对象：

```json
{
  "success": true,
  "data": {
    "orderId": "100000000000000001",
    "state": "PROCESSING",
    "orderStatus": null,
    "reason": null
  }
}
```

前端应把 `orderId` 保留为字符串，通过 `GET /voucher-order/result/{orderId}` 查询。`success=true` 表示接口受理或查询成功；是否建单成功看 `data.state`。`FAILED` 和 `CANCELLED` 是明确终态；`reason` 是业务原因码。

`POST /voucher-order/{orderId}/cancel` 取消自己的未支付订单，也能终结尚未落库的请求。两个新增接口都要求登录，并校验订单归属，其他用户不能查询或取消。

仓库没有前端代码，调用方需要同步调整返回值解析和轮询。历史未迁移订单不由新请求结果接口管理。

当前项目没有支付渠道回调；`OrderTransactionService.confirmPayment` 只是给可信支付处理逻辑使用的内部事务入口，不提供可伪造付款的 HTTP 接口。接入支付渠道时必须先验证通知、金额和交易信息；若付款到达时订单已关闭或超时，调用方负责退款，不得复活订单。

## 配置

下列都是默认值，可放入 application.yaml 覆盖：

```yaml
seckill:
  worker-enabled: true
  claim-idle-millis: 60000
  retry-base-millis: 1000
  retry-max-millis: 60000
  max-attempts: 8
  payment-timeout-millis: 900000
  maintenance-delay-millis: 1000
  audit-delay-millis: 60000
  zone: Asia/Shanghai
```

Pending 实际重试间隔至少受 `claim-idle-millis` 限制。生产环境保持应用主机与 Redis 时钟同步；不要使用测试中的 1ms 接管间隔。

维护任务每轮每类处理最多 100 条，消费每批 20 条。实际负载超出恢复能力时，需要后续的容量评估、限流和背压，不应仅扩大队列。这里只落实 P0/P1，没有实现 P2/P3 的性能扩展。

## 验证方式

集成测试只在显式设置 `seckill.integration=true` 时运行，固定连接 **127.0.0.1:13316 的 hmdp_seckill_test 数据库**和 **127.0.0.1:16389 的 Redis DB 15**，不加载业务 application.yaml。测试会重建该测试库中的四张测试表并清空该 Redis DB，因此这些端口必须指向下列独立临时容器。

```powershell
docker run --detach --name hmdp-p0p1-mysql --publish 127.0.0.1:13316:3306 --env MYSQL_ROOT_PASSWORD=hmdp_test_only --env MYSQL_DATABASE=hmdp_seckill_test mysql:8.0 --default-authentication-plugin=mysql_native_password
docker run --detach --name hmdp-p0p1-redis --publish 127.0.0.1:16389:6379 redis:7-alpine redis-server --save "" --appendonly no
# 等待 MySQL 就绪后执行；临时测试口令仅用于上述隔离容器。
mvn -Dseckill.integration=true -Dtest=SeckillReliabilityTest test
docker stop hmdp-p0p1-mysql hmdp-p0p1-redis
```

测试包括：100 份库存的 400 次并发请求、绕过 Redis 的并发数据库扣减、相同用户不同订单号并发、数据库插入故障回滚、提交后 ACK 前中断、Pending 接管与退避、坏消息隔离、重试上限、数据库离线不 ACK、重复回补、迟到消息、支付取消竞争、超时取消、结果归属校验、活动校验和初始化重试。

本套测试没有运行原 `HmDianPingApplicationTests`：原测试读取业务配置，并包含写入业务 Redis 和批量导入的操作。本次测试使用真实 MySQL / Redis，但不代表完成生产部署或高可用切换压测。

本次验证结果：执行 `mvn clean -Dseckill.integration=true -Dtest=SeckillReliabilityTest test`，20 项测试全部通过（0 failures / 0 errors / 0 skipped）。测试后两个临时容器已停止，未修改业务数据库。

## 运维边界

- Redis 需配置持久化、容量保护和备份。Lua 保证命令执行期间不被其他请求插入，但不提供 MySQL 式自动回滚。本次脚本预检 key 类型，避免已知类型错误发生在扣减之后。
- Redis 全量丢失或故障切换丢写时，不保证“已受理请求零丢失”。数据库条件扣减仍限制最终订单库存；缺失预约/库存的同步任务保留并报警，需要暂停受理、结合数据库和持久化数据人工恢复，不能盲目重置库存。
- 重点观察 `SECKILL_STOCK_DRIFT`、`SECKILL_SYNC_BACKLOG`、Pending 大小、最老消息等待时间及 dead Stream。日志需接入实际告警系统。
- 不对活动中的库存、预约、购买资格随意设置 TTL；到期自动删除不能替代取消和库存释放。
- 本版没有自动裁剪 Stream 或删除历史幂等记录。归档必须在所有消费者完成、预约终结、对账完成后实施，不能裁掉未确认消息或仍可能被重放的幂等记录。
- 当前退款状态没有独立返库存业务；只有取消未支付订单返库存。若增加已支付退款或补货，需要同时扩展库存账本和对账口径。
