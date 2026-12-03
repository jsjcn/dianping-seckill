# 数据库微批改造实测报告

测试日期：2026-09-30。三个独立 JVM，共 24 个场景；无人工延迟、无拒单，所有场景均成功创建 512 笔唯一订单并校验库存守恒。

| 测量范围 | 活动数 | 原方案 单/秒 | 微批 单/秒 | 中位数之比 |
|---|---:|---:|---:|---:|
| transaction | 1 | 134.74 | 2742.35 | 20.35× |
| transaction | 32 | 148.36 | 209.85 | 1.41× |
| worker | 1 | 78.12 | 174.15 | 2.23× |
| worker | 32 | 75.60 | 104.92 | 1.39× |

## 证据与口径

单热点的 512 单：显式事务提交从 512 次降到 16 次，事务内 SELECT/INSERT/UPDATE 总数从 3584 降到 112。纯事务吞吐提高约 20.35 倍，但完整 worker 还包含逐条 Redis 操作和 outbox 同步，只有约 2.23 倍；简历应优先写后者。

这里的 worker 完整范围是“预先入队后的消息消费、校验、落单、ACK、结果同步全部完成”，不包含 HTTP 和入队。所有订单预先可用，所以属于积压清空能力，不代表在线请求响应延迟。transactionP99Millis 是单个事务耗时，批事务覆盖多单，不能当作用户订单 P99 对比。

32 活动是均匀随机分配，合批密度下降，所以完整 worker 收益降至 1.39 倍。原 worker 的三次结果范围 38.47–85.10 单/秒，微批 99.41–106.30；存在系统波动，不能承诺线上固定提高 39%。单热点原 worker 范围 74.35–81.68，微批 167.75–174.85 单/秒。

三个实验轮次的服务器行锁等待增量均为 0：此次证据支持减少 SQL 和持久事务提交的价值，不能说已测得行锁争用改善。未做精确 fsync 等待分解，不将所有收益归因于磁盘。

## 数据、隔离和资源

用户 ID 来自 UCI Online Retail 导入表，活动分配/库存/流量为固定种子合成；未复刻真实购买关联与到达分布。业务表为空表起测，无历史规模声明。原始 retail_event 541909 行保留。

MySQL 容器 2 CPU / 1.5 GiB；Redis 1 CPU / 256 MiB；JVM 堆 384 MiB。三轮最低主机空闲内存 8.771 GiB，最高采样 CPU 46.2%，资源保护均未触发。两组均为 innodb_flush_log_at_trx_commit=1、sync_binlog=1、log_bin=1，无持久性降级，无增加硬件。

正确性：SeckillReliabilityTest 36 项通过，包括批内同用户、批次重投、四个并发批次争抢相同用户、尾部库存、插入失败整体回滚、过期/取消不复活、身份冲突、毒消息逐笔回退、创建与取消并发。全部原有 27 项继续通过。

## 简历表述

> 针对秒杀逐单事务的 SQL 往返与提交开销，实现按活动聚合的有界微批落单，结合数据库唯一约束、请求终态、尾部库存分配和失败逐笔回退保证一人一单与库存一致性；在 2 CPU / 1.5 GiB MySQL、完整持久化设置下，单热点 512 单消费至结果同步吞吐由 78 提升至 174 单/秒（3 次测试中位数，约 2.23 倍），通过 36 项并发及故障测试。

不要写“数据库性能提升 20 倍”而省略范围；不要将微批称为原创算法；不要声称解决所有数据库慢问题。此方案的应用价值在于减少相同业务结果需要的数据库工作，而非普遍替代索引优化或容量规划。

## 复现与原始证据

先按[独立测试容器说明](seckill-reliability.md#验证方式)创建 MySQL 和 Redis，再从 `hm-dianping/` 目录准备 UCI Online Retail 数据并运行实验。原始交易数据从 UCI 按需下载。

```powershell
python -m pip install openpyxl psutil
Invoke-WebRequest 'https://archive.ics.uci.edu/static/public/352/online%2Bretail.zip' -OutFile 'benchmark/data/online-retail.zip'
python scripts/prepare_retail.py
python scripts/import_retail.py
./scripts/database-benchmark.ps1 -Maven (Get-Command mvn.cmd).Source -Jdk $env:JAVA_HOME
```

[数据来源与校验值](../benchmark/data/provenance.json) · [第一轮原始结果](../benchmark/results/database-throughput-0.json) · [第二轮](../benchmark/results/database-throughput-1.json) · [第三轮](../benchmark/results/database-throughput-2.json) · [微批设计](database-microbatch-design.md)
