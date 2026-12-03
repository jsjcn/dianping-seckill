# 点评智能客服

顾客从门店或优惠券进入 `/support/`，用原点评登录身份查询本人订单、咨询用券条件。客服按门店、券和版本查找已审核政策，订单取消需要用户确认。

| 组件 | 实现 |
| --- | --- |
| [客服后端](src/main/) | Java 21、Spring Boot、MySQL、Lucene。负责身份校验、会话、政策检索、订单工具和人工工单。 |
| [顾客与工作台界面](frontend/src/) | React、TypeScript。页面通过 Nginx 与点评业务共用一个站点。 |
| [向量和重排服务](embedding/rag_embeddings/) | Python、FastAPI、BGE。模型按需下载，权重挂载到容器。 |

从仓库根目录按[部署说明](../docker/README.md)启动。智能问答使用 `DEEPSEEK_API_KEY`，用券回答依赖已审核发布的对应门店政策。
