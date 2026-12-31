# Mtts 本地 HTTP 网关 —— 接口文档

App 内置一个纯 `ServerSocket` 实现的极简 HTTP 服务（`server/LocalHttpServer.kt`），
用于在局域网内用外部程序调用 App 里的离线 TTS 引擎。

- 监听：`0.0.0.0:<端口>`，默认 **8080**；被占用时自动向后找第一个可用端口
- 实际端口：`GET /health` 返回的 `port` 字段
- 协议：HTTP/1.0 与 HTTP/1.1 均可；**只支持 GET**
- 编码：请求参数 UTF-8 百分号编码；响应 `Content-Type` 见各接口
- 令牌：见 App **设置 → HTTP 网关 → 认证令牌**（首启随机生成，形如 `mtts-` + 64 位 hex）

---

## 认证

除 `/health` 外，所有接口都要令牌，二选一：

```
X-Auth-Token: <token>
```
```
Authorization: Bearer <token>
```

header 名不区分大小写（`x-auth-token` 也认）。

**令牌格式**：`mtts-` + 64 位十六进制，例如

```
mtts-55721e3e60ec00e540d3b5dc733ce177eb6c624bcfb01835bd623c1303ffed34
```

`mtts-` 前缀是**令牌的一部分，必须一起带上**。设置页里也支持自定义令牌，
填什么都会自动补 `mtts-`（已带则不重复加）；清空后保存会重新生成。

失败返回 `401`：

```json
{
  "error": "未授权：缺少或错误的令牌",
  "hint": "请求头填 X-Auth-Token: <令牌>，或 Authorization: Bearer <令牌>；令牌见 App 设置 → HTTP 网关"
}
```

---

## 通用容错

| 场景 | 处理 |
|---|---|
| 不传 `engine` | `/voices` 返回全部引擎汇总 |
| `engine` 大小写 | 统一转小写后查表，`ZipVoice` = `zipvoice` |
| 路径末尾多斜杠 | `/api/v1/voices/` 等价 `/api/v1/voices` |
| 走 HTTP 代理（请求行是绝对 URI） | 自动剥离协议与主机后再路由 |
| 浏览器跨域 | `OPTIONS` → `204` + CORS 头；所有响应带 `Access-Control-Allow-Origin: *` |

---

## 1. 健康检查

```
GET /health
```

**无需令牌**。用于确认服务在线、拿实际端口、看已注册引擎。

```bash
curl "http://192.168.1.188:8080/health"
```

```json
{
  "ok": true,
  "port": 8080,
  "version": 1,
  "auth": "X-Auth-Token",
  "engines": ["microsoft", "sougou", "bdetts", "sherpa", "zipvoice", "mili", "anytts"]
}
```

---

## 2. 引擎状态

```
GET /api/v1/status
GET /api/v1/engines
```

两个接口内容基本一致，`/engines` 多一个 `category` 字段。

```bash
curl "http://192.168.1.188:8080/api/v1/engines" -H "X-Auth-Token: $T"
```

```json
{
  "engines": [
    {"code": "microsoft", "name": "微软嵌入式", "status": "已就绪", "category": "OFFLINE"},
    {"code": "sougou",    "name": "搜狗离线",   "status": "已就绪", "category": "OFFLINE"},
    {"code": "bdetts",    "name": "百度TTS",    "status": "已就绪", "category": "OFFLINE"},
    {"code": "sherpa",    "name": "Sherpa离线", "status": "已就绪", "category": "OFFLINE"},
    {"code": "zipvoice",  "name": "ZipVoice克隆", "status": "已就绪", "category": "OFFLINE"},
    {"code": "mili",      "name": "mili 离线神经语音", "status": "已就绪", "category": "OFFLINE"},
    {"code": "anytts",    "name": "anytts 超轻量神经语音", "status": "已就绪", "category": "OFFLINE"}
  ]
}
```

---

## 3. 音色列表

### 3.1 全部引擎汇总（不传 engine）

```
GET /api/v1/voices
```

```bash
curl "http://192.168.1.188:8080/api/v1/voices" -H "X-Auth-Token: $T"
```

```json
{
  "total": 67,
  "engines": {
    "microsoft": {"name": "微软嵌入式", "count": 2,  "voices": [ ... ]},
    "sougou":    {"name": "搜狗离线",   "count": 24, "voices": [ ... ]},
    "bdetts":    {"name": "百度TTS",    "count": 33, "voices": [ ... ]},
    "sherpa":    {"name": "Sherpa离线", "count": 0,  "voices": []},
    "zipvoice":  {"name": "ZipVoice克隆","count": 8, "voices": [ ... ]},
    "mili":      {"name": "mili 离线神经语音","count": 3, "voices": [ ... ]},
    "anytts":    {"name": "anytts 超轻量神经语音","count": 1, "voices": [ ... ]}
  }
}
```

### 3.2 单个引擎

```
GET /api/v1/voices?engine=<code>
```

```bash
curl "http://192.168.1.188:8080/api/v1/voices?engine=zipvoice" -H "X-Auth-Token: $T"
```

```json
{
  "engine": "zipvoice",
  "kind": "OFFLINE",
  "count": 8,
  "voices": [
    {"shortName": "clone::cv_mxh7m5cx",   "name": "bufeiyan",           "locale": "zh-CN"},
    {"shortName": "clone::cv_mxh4mrdw",   "name": "zh-CN-XiaoxiaoNeural","locale": "zh-CN"},
    {"shortName": "clone::cv_mxh16807",   "name": "内置_leijun-1",       "locale": "zh-CN"},
    {"shortName": "clone::cv_mxh167yy",   "name": "内置_news-female-2",  "locale": "zh-CN"},
    {"shortName": "clone::cv_mxh167x0",   "name": "内置_news-female",    "locale": "zh-CN"},
    {"shortName": "clone::cv_mxe3fjgz",   "name": "云希",                "locale": "zh-CN"},
    {"shortName": "clone::cv_mxe3fjgw",   "name": "班尼特",              "locale": "zh-CN"},
    {"shortName": "clone::cv_mxe3fjgr",   "name": "步非烟",              "locale": "zh-CN"}
  ]
}
```

**字段说明**

| 字段 | 含义 |
|---|---|
| `shortName` | 合成时 `voice` 参数该填的值 |
| `name` | 显示名（也可直接当 `voice` 用，接口会自动反查） |
| `locale` | 语言标签 |

**引擎不存在**时返回：

```json
{"error": "引擎 foo 不存在", "available": ["microsoft", "sougou", "bdetts", "sherpa", "zipvoice", "mili", "anytts"]}
```

**音色为空**时额外带 `hint` 说明原因：

```json
{"engine": "sherpa", "kind": "OFFLINE", "count": 0, "voices": [],
 "hint": "voice/sherpa 下没有含 .onnx 的模型目录，先到 设置 → Sherpa 模型下载 装一个"}
```

---

## 4. 单段合成

```
GET /api/v1/synthesize?engine=<code>&text=<文本>[&voice=..][&speed=..][&volume=..][&pitch=..]
```

```bash
curl "http://192.168.1.188:8080/api/v1/synthesize?engine=zipvoice&voice=clone::cv_mxh7m5cx&text=你好" \
     -H "X-Auth-Token: $T" -o out.wav
```

| 参数 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `engine` | ✅ | — | 引擎 code |
| `text` | ✅ | — | 待合成文本，URL 编码 |
| `voice` | ❌ | 该引擎第一个音色 | 三种写法都行，见下 |
| `speed` | ❌ | `1.0` | 语速倍率 |
| `volume` | ❌ | `1.0` | 音量倍率 |
| `pitch` | ❌ | `0.0` | 音调偏移 |

**`voice` 的三种写法**

| 写法 | 例子 |
|---|---|
| `shortName`（推荐） | `clone::cv_mxh7m5cx` |
| 显示名 | `内置_leijun-1` |
| `shortName` 的 `::` 尾段 | `cv_mxh7m5cx` |

**响应**：`200` + `audio/wav`

- 44.1 kHz / 16 bit / 单声道
- 各引擎原生采样率不同，服务端已统一重采样到 44.1 kHz

```
HTTP/1.1 200 OK
Content-Type: audio/wav
Content-Length: 14380
Cache-Control: no-store
Access-Control-Allow-Origin: *
```

**失败**

| 情况 | 码 | 响应 |
|---|---|---|
| 缺 `engine` 或 `text` | 400 | `{"error":"缺少 engine/text 参数"}` |
| 引擎不存在 | 404 | `{"error":"引擎 xxx 不存在"}` |
| 合成异常 | 500 | `{"error":"合成失败: <原因>"}`（如 `克隆音色不存在: xxx`） |

---

## 5. 角色识别

```
GET /api/v1/detect?text=<整段小说文本>
```

走 App 内的 NER 对话分析，不合成音频，只返回识别到的说话人。

```bash
curl -G "http://192.168.1.188:8080/api/v1/detect" \
     --data-urlencode 'text=张三说：“你好。”李四回答：“我很好。”' \
     -H "X-Auth-Token: $T"
```

```json
{
  "ok": true,
  "count": 2,
  "roles": [
    {"name": "李四", "rule": "模型识别（NER）", "gender": "女", "count": 7},
    {"name": "张三", "rule": "模型识别（NER）", "gender": "男", "count": 6}
  ]
}
```

按出现次数降序。

---

## 6. 对话合成

```
GET /api/v1/synthesize_dialog?text=<整段文本>[&speed=..][&volume=..][&pitch=..]
```

整段文本 → 识别说话人/旁白 → 按角色分配音色 → 逐段合成 → 拼接为一条 WAV 返回。
不走 `engine` 参数，用的是 App 里当前选中的引擎与音色方案。

```bash
curl -G "http://192.168.1.188:8080/api/v1/synthesize_dialog" \
     --data-urlencode 'text=张三说：“你好。”李四回答：“我很好。”' \
     -H "X-Auth-Token: $T" -o dialog.wav
```

**响应**：`200` + `audio/wav`（44.1 kHz / 16 bit / 单声道），进度不可见，整段完成后一次性返回。
文本较长时耗时明显（每段都要跑一次合成），客户端超时请放宽到 3 分钟以上。

---

## 7. 读日志

```
GET /api/v1/logs[?tab=file|speech|full|logcat][&n=<行数>][&level=all|error|warn|info|debug]
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `tab` | `file` | `speech` = 朗读日志；`full` = 完整日志（需在设置中开启）；`file` = 完整日志开启时取完整日志，否则取朗读日志；`logcat` = 系统 logcat |
| `n` | `2000` | 取末尾多少行 |
| `level` | `all` | 按级别过滤 |

```bash
curl "http://192.168.1.188:8080/api/v1/logs?tab=file&n=200&level=error" -H "X-Auth-Token: $T"
```

```json
{
  "ok": true,
  "source": "file",
  "level": "all",
  "lines": 8638,
  "bytes": 909440,
  "log": "21:51:16.543 [D] mtts/BdTTS: synthesize ok bytes=27840\n..."
}
```

---

## 完整调用示例

```bash
IP=192.168.1.188
T=<设置页里的令牌，以 mtts- 开头>

# 1. 确认在线 + 拿实际端口
curl "http://$IP:8080/health"

# 2. 看有哪些引擎
curl "http://$IP:8080/api/v1/engines" -H "X-Auth-Token: $T"

# 3. 看全部音色
curl "http://$IP:8080/api/v1/voices" -H "X-Auth-Token: $T"

# 4. 用第一个音色合成
VOICE=$(curl -s "http://$IP:8080/api/v1/voices?engine=microsoft" -H "X-Auth-Token: $T" \
        | grep -o '"shortName":"[^"]*"' | head -1 | cut -d'"' -f4)
curl "http://$IP:8080/api/v1/synthesize?engine=microsoft&voice=$VOICE&text=你好世界" \
     -H "X-Auth-Token: $T" -o hello.wav
```

---

## 注意事项

- **只支持 GET**，`POST/PUT/DELETE` 一律 `405`。
- 令牌首启随机生成，**每台设备不同**，不受版本升级影响，格式为 `mtts-` + 64 位 hex。
  旧版本的固定值 `mttsdev123` 已被自动替换成随机串。
- 早期版本生成的**无前缀**令牌会在升级后首次读取时自动补上 `mtts-` 并写回磁盘，
  所以老用户只需在调用处加前缀，不必重新抄令牌。
- 改动端口或令牌后需点「保存并重启」才生效。
- 局域网内任何知道令牌的人都能调用，**不要把令牌贴到公开地方**。
- 服务由 App 进程持有，App 被强制停止后端口随之关闭。
