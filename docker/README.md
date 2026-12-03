# 本地部署

以下命令使用 PowerShell 7 和 Docker Compose（Linux 容器），从包含 `compose.yaml` 的目录运行。

## 配置环境

首次启动时生成本地数据库密码和服务间令牌。生成的 `.env` 供本机使用。

```powershell
if (-not (Test-Path -LiteralPath .env)) {
    Get-Content -LiteralPath .env.example | ForEach-Object {
        if ($_ -match '^(HMDP_MYSQL_ROOT_PASSWORD|HMDP_DB_PASSWORD|HMDP_BUSINESS_TOKEN|RAG_INTERNAL_TOKEN)=$') {
            $setting = $Matches[1]
            $random = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(24)).ToLowerInvariant()
            "$setting=$random"
        } elseif ($_ -eq 'HMDP_HF_HUB_CACHE=') {
            'HMDP_HF_HUB_CACHE=' + (Join-Path $env:USERPROFILE '.cache/huggingface/hub').Replace('\','/')
        } else {
            $_
        }
    } | Set-Content -LiteralPath .env -Encoding utf8NoBOM
}
docker compose config --quiet
```

## 运行秒杀与门店页面

```powershell
docker compose up -d --build --wait mysql redis business gate
docker compose up -d --build --no-deps --wait web
```

默认入口为 [http://localhost:18080](http://localhost:18080/)。空数据库首次启动时导入 14 家门店、10 个分类及示例券。通过[门店分类接口](http://localhost:18080/api/shop-type/list)可以验证入口转发。手机网页源码位于 [h5/](../h5/)，Nginx 为下单路由执行限流检查。[压测方法](../hm-dianping/docs/gateway-rate-limit.md)

## 启用客服

准备本地 BGE 缓存。如果修改了 `HMDP_HF_HUB_CACHE`，将下面的 `$hub` 设为同一路径。

```powershell
docker compose build embedding
$hub = Join-Path $env:USERPROFILE '.cache/huggingface/hub'
New-Item -ItemType Directory -Force $hub | Out-Null
docker run --rm --user 0:0 --mount "type=bind,source=$hub,target=/models" -e HF_HUB_CACHE=/models hmdp-embedding:local python /app/download_model.py
docker run --rm --user 0:0 --mount "type=bind,source=$hub,target=/models" -e HF_HUB_CACHE=/models hmdp-embedding:local python /app/download_reranker.py
docker compose up -d --build --wait web
```

在 `.env` 中配置自己的 `DEEPSEEK_API_KEY` 后可使用模型问答。顾客使用点评登录身份访问[客服页面](http://localhost:18080/support/)，用券咨询需要发布对应政策。登录验证码在当前演示流程中写入 Redis，使用本人测试手机号请求验证码后，可通过 `docker compose exec -T redis redis-cli GET login:code:<测试手机号>` 读取。

## 关闭

```powershell
docker compose stop
```
