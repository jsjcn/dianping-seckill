# 秒杀网关自适应限流

## 怎么工作

1. 用户提交秒杀请求，Nginx 在转发给 Java 之前，通过内部子请求调用独立的限流服务。
2. 限流服务用一段 Redis Lua 同时读取待处理订单数、补令牌、尝试扣一个令牌。每个通过的请求消耗一个令牌。所有网关共享同一个桶。
3. 有令牌就转给 Java，无令牌就由 Nginx 返回 HTTP 429，提示 1 秒后再试。查单和取消订单可以照常访问。

待处理订单数取自 `ZCARD seckill:v2:pending`。订单受理时进入集合，最终结果同步回 Redis 后移出集合。业务层的旧限流判断已经移除，库存检查、重复下单检查及失败补偿仍由订单服务执行。

默认每秒补充的令牌数为 `300 × max(0, 1 − 待处理订单数 / 32)`，桶最多存 8 个。积压 0 单时每秒补 300 个，16 单时补 150 个，看到积压达到 32 单时暂停放行。消费者继续工作，积压下降后，下一次请求就会按新的速度补令牌。已经转发、尚未入队的请求仍可能增加积压，因此 32 是调节目标。每次拒绝仍有一次网关检查和 Redis 开销。

限流参数分别为 `GATE_MAX_RPS`、`GATE_PENDING_TARGET`、`GATE_BURST`。多个限流实例使用相同参数和同一 Redis 数据库。当前数值是本机单热点实验的配置。限流服务不可达或 Redis 检查失败时，下单入口返回 503。

令牌桶的速率和突发额度参考 [AWS API Gateway](https://docs.aws.amazon.com/apigateway/latest/developerguide/api-gateway-request-throttling.html)。依据后台积压调整入口流量参考 [Amazon Builders’ Library](https://aws.amazon.com/builders-library/avoiding-insurmountable-queue-backlogs/)。网关在转发前向独立服务询问是否放行，这种结构也见于 [Envoy 全局限流](https://www.envoyproxy.io/docs/envoy/latest/intro/arch_overview/other_features/global_rate_limiting.html)。本项目的线性补充公式与参数由本项目选择。

## 实验结果

本机 Docker，Nginx、Java 订单服务、Redis 7、MySQL 8。每轮 16 秒，每秒 120 个已登录的不同用户请求同一张券，共 1,920 个请求，库存充足。中间约 7 秒，测试库用触发器为每笔订单插入增加 25 ms，随后自动恢复。关闭、固定 300 和自适应三种策略各运行三轮，轮换顺序。另补测固定 40 的三轮对照。表中每列取三轮中位数。

| 入口策略 | 到达 Java | 网关 429 | 采样积压峰值 | 订单完成 P99 | 1 秒内完成 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 关闭限流 | 1,920 | 0 | 620 | 5,057 ms | 960 |
| 固定令牌桶，300 个/秒 | 1,920 | 0 | 609 | 4,980 ms | 971 |
| 固定令牌桶，40 个/秒 | 647 | 1,273 | 66 | 1,534 ms | 569 |
| 自适应令牌桶，最高 300 个/秒 | 1,346 | 574 | 32 | 940 ms | 1,346 |

三种令牌桶的容量都是 8。固定 300 的速率高于本轮每秒 120 个请求的输入，所以慢库出现后仍会放行大多数请求。固定 40 可以压低积压，但数据库恢复后仍按每秒约 40 单放行。自适应组少受理了 574 单，但每轮所有已受理订单都在 1 秒内完成。各组最终的 MySQL 订单数、不同买家数、已同步成功数均与受理数一致，Redis 和 MySQL 的剩余库存一致。没有把 429 计作成功。每个测试券均独立核对 Tomcat 访问日志，进入 Java 的下单请求数与受理数一致。

每 50 ms 采样待处理集合。完成延迟从 Redis 受理订单起算，到 MySQL 记录结果已同步回 Redis 为止，仅统计成功受理的订单。每轮数据库恢复后的最后 3 秒，自适应组每秒均成功受理 120 单。另测正常数据库、40 请求/秒、5 秒，关闭和自适应两组都受理并按时完成 200 单。原始逐轮数据含 HTTP 延迟、每秒结果、注入时间和库存核对。[原始数据](../benchmark/gateway/results.json)

独立验证了拒绝路径。积压达到目标时，匿名下单直接返回 429 和 `Retry-After: 1`，同期查单和取消仍进入原登录校验。停止限流服务后，下单返回 503，门店查询仍返回 200。30 项订单可靠性测试和 12 项业务桥接测试通过。

**简历表述**　在 Nginx 秒杀入口实现基于订单积压反馈的 Redis 自适应令牌桶。在本机 120 请求/秒的慢库压测中，较关闭限流将积压峰值从 620 单降至 32 单，已受理订单完成 P99 从 5.06 秒降至 0.94 秒。

## 运行与复现

从仓库根目录运行，先按[部署说明](../../docker/README.md)准备 `.env`。默认网关位于 `127.0.0.1:18080`。

下面的实验单独使用 Compose 项目 `hmdp-gateway-bench`、独立数据卷和端口 18180。测试脚本复用已有 HTTP 发压器与对账逻辑。运行环境为 Windows、Docker、Python（含 psutil）。

```powershell
docker compose build business gate web
docker compose -p hmdp-gateway-bench -f hm-dianping/benchmark/http-qps/compose.yaml -f hm-dianping/benchmark/gateway/compose.yaml up -d --wait
docker run --rm -v "${PWD}/hm-dianping/benchmark/http-qps:/src" -w /src -e GOOS=windows golang:1.26.11-bookworm go build -o load.exe load.go
python hm-dianping/benchmark/gateway/run.py
docker compose -p hmdp-gateway-bench -f hm-dianping/benchmark/http-qps/compose.yaml -f hm-dianping/benchmark/gateway/compose.yaml stop
```
