# 黑马点评秒杀

秒杀下单由 Nginx 做自适应限流。网关读取 Redis 中尚未处理完的订单数，积压越多，令牌发得越慢。请求被限流时，Nginx 直接返回 HTTP 429。实现、启动步骤、对照实验和简历表述见[网关限流实测](docs/gateway-rate-limit.md)。

业务层负责一人一单、库存预扣和异步落库。Lua 将成功受理的订单写入 Redis Stream 和待处理集合，消费端将结果同步回 Redis 后移出集合。[订单可靠性与 V2 迁移](docs/seckill-reliability.md)

数据库写入默认按活动使用微批事务。详见[数据库写入设计](docs/database-microbatch-design.md)和[微批实测](docs/database-microbatch-report.md)。
