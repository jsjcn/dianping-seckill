<h1 align="center">黑马点评 · 优惠券秒杀系统</h1>

<p align="center">基于 Spring Boot、Redis Stream 和 MySQL 的本地生活点评项目</p>

<p align="center">
  <a href="#项目截图">项目截图</a> ·
  <a href="#两项改进">两项改进</a> ·
  <a href="#下单流程">下单流程</a> ·
  <a href="#本地运行">本地运行</a>
</p>

用户可以在手机网页里浏览附近门店、抢购限时优惠券，也可以从券卡进入客服，询问使用规则或查询自己的订单。

项目围绕秒杀链路做了两项改进。**入口根据订单积压调整流量，消费端把同一活动的多笔订单合并写入 MySQL。**

## 项目截图

| 浏览附近门店 | 在门店抢券 | 咨询用券规则 |
| :---: | :---: | :---: |
| <img src="docs/screenshots/shops.jpg" width="220" alt="美食门店列表，展示评分、人均消费和距离"> | <img src="docs/screenshots/vouchers.jpg" width="220" alt="演示门店的限时抢购券，展示价格、余量和抢购入口"> | <img src="docs/screenshots/coupon-support.jpg" width="220" alt="顾客从优惠券发起咨询，客服展示对应的用券政策"> |

## 两项改进

### 1. 在 Nginx 网关按订单积压调整放行速度

秒杀接口把订单放入队列就可以应答。数据库写慢时，用户仍能很快收到“已受理”，但订单要排很久才能完成。固定限速设得高，慢库时容易积压。设得低，数据库恢复后又用不满处理能力。

Nginx 在转发下单请求前询问限流服务。服务读取 Redis 中**已受理、尚未同步最终结果的订单数**，用它调节共享令牌桶。默认积压 0 单时每秒补 300 个令牌，16 单时补 150 个，达到 32 单时暂停放行。积压下降后自动提速。拿不到令牌的请求由网关直接返回 `429`，省去 Java 登录校验和下单处理。查单和取消订单走各自的接口。

**慢库压测**每秒发送 120 个请求，每轮共 1,920 个。中间约 7 秒让 MySQL 每插入一单多耗时 25 毫秒，随后恢复。下表取本机三轮中位数。P99 表示 99% 的已受理订单在这个时间内完成结果同步。

| 入口策略 | 采样积压峰值 | 已受理订单完成 P99 | 1 秒内完成的订单 |
| --- | ---: | ---: | ---: |
| 关闭限流 | 620 单 | 5.06 秒 | 960 单 |
| 固定每秒 300 个令牌 | 609 单 | 4.98 秒 | 971 单 |
| 固定每秒 40 个令牌 | 66 单 | 1.53 秒 | 569 单 |
| **自适应令牌桶** | **32 单** | **0.94 秒** | **1,346 单** |

自适应组在入口拒绝了 574 个请求，一秒内完成的订单比关闭限流时多了 386 单。Java 访问日志确认，收到 `429` 的请求都在进入业务服务前被拦住。数据库恢复后的最后 3 秒，每秒 120 个请求全部通过。[令牌桶实现](gateway/bucket.lua) · [完整实验与原始数据](hm-dianping/docs/gateway-rate-limit.md)

### 2. 将同一活动的订单合并到一个 MySQL 事务

同一张券连续卖出 32 单，逐单落库就要做 32 次事务提交。改造后，消费者每次从 Redis Stream 读取最多 32 条已有消息，按活动分组。同一组在一个事务里检查重复购买、扣减库存、批量写入订单。有几单就处理几单，无需等满 32 单。

订单插入失败时，整批事务回滚，再逐笔处理。数据库通过“用户 ID + 优惠券 ID”唯一约束保证一人一单，库存只扣除实际成交的份数。[消费者实现](hm-dianping/src/main/java/com/hmdp/service/seckill/SeckillOrderWorker.java) · [批量事务实现](hm-dianping/src/main/java/com/hmdp/service/seckill/OrderTransactionService.java)

**消费吞吐压测**每轮预先入队 512 单，用真实 MySQL 测量从消费消息到订单结果同步完成的速度。各组均完成全部订单并核对库存，以下为三轮中位数。

| 订单分布 | 逐单提交 | 按活动合批 | 吞吐倍数 |
| --- | ---: | ---: | ---: |
| 全部购买同一张券 | 78.12 单/秒 | **174.15 单/秒** | **2.23 倍** |
| 分散在 32 个活动 | 75.60 单/秒 | 104.92 单/秒 | 1.39 倍 |

单热点场景中，512 单的事务提交从 **512 次降到 16 次**。订单分散后，每批能合并的同活动订单变少，收益也随之下降。这里测量的是消费者清空积压的速度。[实验条件与结果](hm-dianping/docs/database-microbatch-report.md)

## 下单流程

```mermaid
flowchart TD
    U["用户提交秒杀请求"] --> N["Nginx 网关"]
    N --> G{"限流服务检查 Redis 令牌桶"}
    G -->|没有令牌| R["网关返回 HTTP 429"]
    G -->|取得令牌| J["转给 Java，校验登录身份"]
    J --> A["Redis Lua 检查活动、库存和重复购买"]
    A -->|受理新订单| Q["预扣库存，写入 Stream 和待处理集合"]
    Q --> W["消费者按活动分组，在 MySQL 事务中落单"]
    W --> F["同步订单结果，从待处理集合移除"]
    Q -.->|待处理订单数| G
```

用户凭受理时返回的订单号查询最终结果。处理失败或发生重复投递时，业务层按订单状态执行重试、去重或补偿。[订单可靠性设计](hm-dianping/docs/seckill-reliability.md)

## 本地运行

在含有 `compose.yaml` 的仓库根目录操作。以下命令适用于 PowerShell 和使用 Linux 容器的 Docker Compose。

1. 将 `.env.example` 复制为 `.env`，分别填写两个 MySQL 密码和两个内部服务令牌。部署文档提供了自动生成这四个值的命令。[配置模板](.env.example) · [环境准备](docker/README.md)
2. 启动核心服务，读取门店分类，验证 Java、MySQL 和 Redis 已连通。

   ```powershell
   docker compose up -d --build --wait mysql redis business gate
   docker compose exec -T business curl -fsS http://127.0.0.1:8081/shop-type/list
   ```

3. 启动 Nginx 和仓库内的手机网页。先运行上一步的核心服务，再执行下面的命令即可体验门店与秒杀接口。

   ```powershell
   docker compose up -d --build --no-deps --wait web
   ```

打开[点评首页](http://localhost:18080/)，从「美食」进入门店。完整用券咨询另需启动客服和模型服务，步骤见[本地部署](docker/README.md)。[手机网页源码](h5/)

| 模块 | 主要技术 | 代码与说明 |
| --- | --- | --- |
| 网关与限流 | Nginx、Go、Redis Lua | [Nginx 路由](docker/nginx.conf) · [限流服务](gateway/) |
| 点评与订单 | Java 8、Spring Boot、MyBatis-Plus、Redis Stream、MySQL 8 | [业务模块](hm-dianping/) |
| 智能客服 | Java 21、Spring Boot、React、BGE | [客服模块与运行说明](support-service/README.md) |
