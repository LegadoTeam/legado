# 阅读[API](/app/src/main/java/io/legado/app/api/controller)

## 对于[Web](/app/src/main/java/io/legado/app/web/)的配置

您需要先在设置中启用"Web 服务"。

网络范围和登录要求分别设置，修改开关不会主动启动服务。

- 「允许局域网访问 Web 服务」默认开启。HTTP 和 WebSocket 分别使用设置的端口和下一个端口，默认为 `1122` 和 `1123`。开启时绑定系统确认的非 VPN Wi-Fi 或以太网私有 IPv4 地址：优先使用当前网络，开启 VPN 时从系统列出的非 VPN Wi-Fi 或以太网中选择。关闭局域网访问或没有符合条件的地址时仅监听 `127.0.0.1`。网络断开或变化后按网络身份和地址重新确认绑定，以通知显示的地址为准。
- 「Web 统一登录」默认关闭。打开网页可直接查看书架。原有「访问令牌保护」默认开启，仍保护书源写入、搜索、调试、HTTP 日志等接口和 WebSocket，具体接口见 `GET /llms.txt`。Web 与 MCP 访问令牌共用，关闭访问令牌保护会同时影响这些接口与独立的 MCP 服务。
- 开启统一登录后，即使关闭原有令牌保护，除登录页和登录请求外，Web 页面、接口、资源与 WebSocket 都要求登录会话或有效令牌。未登录时，网页跳转登录页，其他请求返回 401。来源违规、权限不足或未开启统一登录时令牌校验失败返回 403。
- 无论开关如何设置，备份、删除、恢复和覆盖式导入必须显式提供令牌，除备份导出外还需开启「危险操作开关」。

> 未开启统一登录时，同一网络的其他设备也可访问书架。HTTP 和 WS 明文传输，请仅在可信局域网短时使用，不要转发到公网。

开启统一登录后，浏览器打开通知中的地址，在登录页输入「其它设置 → 当前访问令牌」。服务器签发仅当前主机的随机 `HttpOnly`、`SameSite=Strict` Cookie，HTTPS 来源加 `Secure`。Cookie 不按端口隔离，不要在同一主机运行不可信的服务。会话只保存在服务内存中，默认 24 小时，在「Web 登录时长」可设 1 至 10080 分钟。首页或书架退出登录（`POST /logout`）、令牌变更、到期或服务重启会使相应会话及连接失效。

脚本调用受保护的接口时携带 `X-Legado-Token`。浏览器直接打开目标设备地址，使用同源请求。通过登录会话写入和建立 WebSocket 连接时必须携带页面的准确 Origin。不要把令牌放进 URL。

`GET /getJsSourceApiTokenRequired` 的响应头 `X-Legado-Web-Login` 表示是否启用统一登录。返回的 `data` 为布尔值，表示书源等受保护操作是否要求认证。开启统一登录时，查询本身也需要认证。

令牌有两种模式：手动令牌留空时，每次启动 Web/MCP 服务都会自动轮换，客户端应重新读取令牌；手动填写后固定不变、不再轮换，且手动令牌以加密形式保存在应用私有偏好中（Android Keystore），不会写入外部目录。清除应用数据或更换设备后 Keystore 密钥会失效，手动令牌会回退为自动模式。自动令牌默认明文镜像到 `Android/data/<包名>/files/api_token.txt`，便于 `adb shell cat` 读取（可在「其它设置」关闭镜像；该文件对同机有存储权限的应用可读）。设置页会显示并可复制当前生效的令牌。

旧 JSON 书源写入接口沿用上述保护规则。搜索和调试 WebSocket 脚本在 Upgrade 握手时使用 `Sec-WebSocket-Protocol: legado, legado.token.<令牌 UTF-8 字节的 base64url，无填充>`，固定协议必须位于第一项。服务端在读取任何 WebSocket 帧前完成验证。浏览器同源状态不作为身份凭据，开启统一登录后网页使用会话 Cookie 和固定协议 `legado`。仅开启访问令牌保护时，网页按需询问令牌并使用上述双协议，令牌只保存在当前页面内存中。

## 使用

所有 POST 请求体都有上限：普通 JSON 接口 32MB，`/addLocalBook` 512MB，`/saveJsSource` 1MiB，`/restoreBackup` 512MB。带请求体时必须提供 `Content-Length`，不支持 `Transfer-Encoding`；超限或带请求体但缺少长度会被直接拒绝并关闭连接。

### Web

以下说明假设您的操作在本机进行，且开放端口为1122。\
请将示例中的主机和端口替换为 Web 服务通知中的实际地址。

#### 插入单个书源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = http://127.0.0.1:1122/saveBookSource
Method = POST
```

#### 插入纯 JavaScript 单文件书源

请求 BODY 为纯 JavaScript 书源脚本文本，`Content-Type` 使用 `text/plain; charset=utf-8`，最大 1 MiB，并且必须提供正确的 `Content-Length`。HTTP 层会去除脚本文本首尾空白，应用随后复用编辑器的提取、校验和保存逻辑；等待其他保存和解析脚本各自最多 30 秒。

直接调用接口时通过 `X-Legado-Token` 请求头发送当前令牌。令牌验证会在读取请求体之前完成。令牌不会进入应用备份，恢复或更换设备后需要重新配置。

覆盖已有书源时会保留启用状态、发现开关、排序、权重、响应时间，以及脚本未声明时的原分组。书源有实质变化时会更新时间并回写脚本中的 `lastUpdateTime`；内容未变化时保留原时间。

接口按脚本声明的 `bookSourceUrl` 新建或覆盖。编辑已有脚本时可通过 `openedSourceUrl` 查询参数传入原书源 URL，以获得与应用内编辑器一致的改名和冲突检查语义。

```
URL = http://127.0.0.1:1122/saveJsSource?openedSourceUrl=原书源URL（可选）
Method = POST
Content-Type = text/plain; charset=utf-8
X-Legado-Token = 当前访问令牌
```

#### 插入多个书源or订阅源

`mode=merge`（默认）按 `bookSourceUrl` 合并写入；`mode=replace` 会先清空现有书源再导入，
属于危险操作，需要同时开启「危险操作开关」并携带访问令牌。`mode` 可以放在 query，
也可以作为表单字段随 body 一起提交；两者同时出现时以 query 为准。该接口请求体上限 32MB，
且不支持 `Transfer-Encoding`。

覆盖式导入：

```
URL = http://127.0.0.1:1122/saveBookSources?mode=replace
Method = POST
Headers = X-Legado-Token: <令牌>
```

合并导入（默认，不带 `mode` 即为 merge）：

```
URL = http://127.0.0.1:1122/saveBookSources
URL = http://127.0.0.1:1122/saveRssSources
Method = POST
```

请求BODY内容为`JSON`字符串，\
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

#### 获取书源

```
URL = http://127.0.0.1:1122/getBookSource?url=xxx
URL = http://127.0.0.1:1122/getRssSource?url=xxx
Method = GET
``` 

#### 获取所有书源or订阅源

```
URL = http://127.0.0.1:1122/getBookSources
URL = http://127.0.0.1:1122/getRssSources
Method = GET
```

#### 删除多个书源or订阅源

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = http://127.0.0.1:1122/deleteBookSources
URL = http://127.0.0.1:1122/deleteRssSources
Method = POST
```

#### 调试源

key为书源搜索关键词，tag为源链接

```
URL = ws://127.0.0.1:1123/bookSourceDebug
URL = ws://127.0.0.1:1123/rssSourceDebug
Message = { key: [String], tag: [String] }
```

#### HTTP 请求日志

HTTP 日志仅在设置中启用“记录 HTTP 日志”后写入内存，最多保留最近 50 条；请求和响应正文单次最多记录 8 KiB，
记录会在写入时脱敏认证信息、Cookie 和常见密钥字段。完整日志仍可能包含敏感业务数据，请保持访问令牌保护或统一登录开启。

```text
URL = http://127.0.0.1:1122/getHttpLogs?limit=50
URL = http://127.0.0.1:1122/getHttpLog?id=1
Method = GET
X-Legado-Token = 当前访问令牌
```

`getHttpLogs` 返回 `{ recording, logs }`，其中 `logs` 为摘要列表；`getHttpLog` 按 id 返回完整的已脱敏记录。

#### MCP 服务

在“我的”开启“MCP 服务”，长按该项复制 Streamable HTTP 地址，默认端口为 `1236`，端点为 `/mcp`。无需开启 Web 服务。
“访问令牌保护”默认开启。启动服务后，打开“我的”→“其它设置”，点击“当前访问令牌”复制令牌。每次 MCP 请求都要通过 `X-Legado-Token` 请求头发送该值。
“手动访问令牌”留空时，每次启动 Web 服务或 MCP 服务都会更换共用的自动令牌。关闭访问令牌保护后可省略该请求头。
无论是否开启令牌保护，服务都保留 SDK 的 Host 和 Origin 校验，只允许本机地址与设备当前局域网地址。服务只应在可信局域网中使用。
端点面向可设置自定义请求头的本地或桌面客户端，不提供浏览器跨域 CORS 预检。

通用 HTTP MCP 客户端可按以下字段配置：

```json
{
  "url": "http://<设备IP>:1236/mcp",
  "headers": {
    "X-Legado-Token": "<当前访问令牌>"
  }
}
```

服务提供 13 个工具：`save_source`、`debug_source`、`list_sources`、`get_source`、`delete_sources`、
`get_http_logs`、`get_http_log`、`set_http_log_recording`、`get_cookies`、`set_cookie`、
`clear_cookies`、`eval_js`、`check_source`。书源写入、删除、调试、日志开关、Cookie 持久层写入和清理、
脚本求值及批量校验均可能修改应用状态。`check_source` 会独立保存校验状态、错误详情和响应时间，保留书源分组和备注。
校验期间若书源被删除或重新保存，该项会标记为未完成，旧校验结果不会覆盖新记录。
客户端取消 MCP 请求不会中止已经启动的应用内校验，可在应用的校验通知中手动停止。
书源全文、未脱敏 Cookie 与已脱敏 HTTP 日志仍可能包含敏感业务数据，请只向可信客户端开放服务。
`debug_source` 返回的调试输出不会脱敏，也可能包含请求参数、书源正文或其他敏感内容。
调试期间会发送 `notifications/message` 日志；请求 `_meta.progressToken` 时还会同步发送
`notifications/progress`。通知超时或客户端不支持通知不会影响最终的完整有界日志结果。
`check_source` 也会在每个书源得到明确结果后发送日志和可选进度通知，最终汇总仍以该次校验会话的结果快照为准。
`get_cookies` 返回持久层与会话层合并后的未脱敏 Cookie；`set_cookie` 只合并写入持久层，
同名会话 Cookie 在当前会话中仍优先；`clear_cookies` 会同时清理持久层、会话层和 WebView Cookie。
`eval_js` 可在应用书源环境执行任意 JavaScript，令牌等同于书源脚本执行权限；求值结果和 `java.log`
输出不会脱敏，也可能访问网络、Cookie、缓存及已绑定书源的数据。传入书源 URL 只绑定其运行时身份，
不会自动执行该书源的 `mainJs`。

服务还会将应用内置 Markdown 帮助文档作为只读 resources 暴露，URI 格式为 `legado://help/<文件名>`，
例如 `legado://help/mcpHelp`（[工具说明](app/src/main/assets/web/help/md/mcpHelp.md)）、`legado://help/jsHelp` 和 `legado://help/ruleHelp`。客户端可先列出 resources，再按 URI 读取，
返回内容使用 UTF-8 和 `text/markdown`，不会修改应用状态。

#### 获取替换规则

```
URL = http://127.0.0.1:1122/getReplaceRules
Method = GET
```

#### 替换规则管理

请求BODY内容为`JSON`字符串，  
替换规则参考[这个文件](/app/src/main/java/io/legado/app/data/entities/ReplaceRule.kt)。

##### 删除

```
URL = http://127.0.0.1:1122/deleteReplaceRule
Method = POST
Body = [ReplaceRule]
```
##### 插入

```
URL = http://127.0.0.1:1122/saveReplaceRule
Method = POST
Body = [ReplaceRule]
```

##### 测试

返回测试文本text替换结果

```
URL = http://127.0.0.1:1122/testReplaceRule
Method = POST
Body = { rule: [ReplaceRule], text: [String] }
```

#### 搜索在线书籍

若想获取对应的书籍的目录正文 请先**插入书籍**以启用缓存，如果试读后决定不添加到书籍，请**删除书籍**

```
URL = ws://127.0.0.1:1123/searchBook
Message = { key: [String] }
```

#### 搜索在线书籍（HTTP）

与上面的 WebSocket 搜索使用同一套引擎，区别是同步等待结果（超时返回部分结果），适合脚本或 AI 调用。

```
URL = http://127.0.0.1:1122/searchBook?key=剑来&limit=100&timeoutSec=40&threadCount=6
Method = GET
Headers = X-Legado-Token: <令牌>
```

参数：`key` 必填；`limit` 默认 100（最大 500）；`timeoutSec` 默认 40（10–120）；
`threadCount` 默认 6（1–16）。只搜索已启用且位于当前搜索范围内的书源。
返回 `{key,total,returned,timedOut,books}`，`books` 为 `SearchBook` 数组，可直接作为 `saveBook` 的输入。

#### 插入书籍

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = http://127.0.0.1:1122/saveBook
Method = POST
```

#### 删除书籍

```
URL = http://127.0.0.1:1122/deleteBook
Method = POST
```

#### 获取所有书籍

```
URL = http://127.0.0.1:1122/getBookshelf
Method = GET
```

获取APP内的所有书籍。

#### 获取书籍章节列表

```
URL = http://127.0.0.1:1122/getChapterList?url=xxx
Method = GET
```

获取指定图书的章节列表。

#### 获取书籍内容

```
URL = http://127.0.0.1:1122/getBookContent?url=xxx&index=1
Method = GET
```

获取指定图书的第`index`章节的文本内容。

#### 获取封面

```
URL = http://127.0.0.1:1122/cover?path=xxxxx
Method = GET
```

#### 获取正文图片

```
URL = http://127.0.0.1:1122/image?url=${bookUrl}&path=${picUrl}&width=${width}
Method = GET
```

#### 保存书籍进度

请求BODY内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookProgress.kt)。

```
URL = http://127.0.0.1:1122/saveBookProgress
Method = POST
```

#### 典型流程

**搜书并加入书架**

1. `GET /searchBook?key=关键词&limit=20`，从 `data.books` 取一本书
2. `POST /saveBook`，`postData` 传该书的 JSON

**备份与恢复**

1. `GET /backup` 下载 zip
2. `POST /restoreBackup`（body 为 zip；需要自动重启时加 `?restart=1`）

#### 接口清单 /llms.txt

`GET /llms.txt` 返回由应用内路由表自动生成的纯文本接口说明，包含方法、路径、参数、鉴权与危险标记，
可直接交给 AI 或脚本解析。

#### 备份与恢复

`GET /backup` 生成并下载备份 zip（与“局域网发送”使用同一套内容，不包含需要密码的 Cookie 备份）。

```
URL = http://127.0.0.1:1122/backup
Method = GET
Headers = X-Legado-Token: <令牌>
```

恢复有两种投递方式。两者都必须先配置并携带访问令牌（不受「访问令牌保护」开关影响），
且需在「设置 → 其它设置 → 危险操作开关」中显式开启。单次上传上限 512 MB。

```
# 直接上传 zip（restart/mode 是 query 参数，body 是原始 zip）
URL = http://127.0.0.1:1122/restoreBackup?restart=1&mode=lan
Method = POST
Headers = X-Legado-Token: <令牌>, Content-Type: application/octet-stream
Body = zip 二进制

# 让设备自行下载
URL = http://127.0.0.1:1122/restoreBackupFromUrl
Method = POST
Headers = X-Legado-Token: <令牌>, Content-Type: application/json
Body = {"url":"http://nas/backup.zip","restart":false,"mode":"lan"}
```

- `mode`：`lan`（默认，与 `GET /backup` 的产出一致）或 `full`（应用内“备份”生成的完整备份，
  包含 Cookie/服务器配置等，可能需要先设置备份密码）
- **`GET /backup` 下载的 zip 必须用默认的 `mode=lan`**；对局域网 zip 用 `mode=full` 会按完整备份语义恢复，
  书籍 `variable` 可能被覆盖为空
- 恢复前会自动生成一份 pre-restore 备份，保留最近 3 份（`filesDir/web_restore/pre/`）；
  `mode=full` 时优先生成完整备份，缺少备份密码时回退为局域网语义（响应中的 `preRestoreMode` 会标明）
- `restart=1`（或 JSON 中 `"restart":true`）时尽力自动重启；**应用在后台时不会杀进程也不会自动拉起**，
  响应会返回 `restartScheduled:false` 和 `restartSkipped:app_in_background`，需要调用方自行启动应用
- 恢复会覆盖书源、书架、阅读进度、阅读设置等数据；`mode=lan` 时不会恢复 Cookie、服务器配置和部分偏好项

#### 危险操作开关

「设置 → 其它设置 → 危险操作开关」默认关闭。关闭时以下接口直接拒绝：

- `POST /restoreBackup`、`POST /restoreBackupFromUrl`
- `POST /deleteBookSources`、`POST /deleteBook`、`POST /deleteRssSources`、`POST /deleteReplaceRule`
- `POST /saveBookSources?mode=replace`（覆盖式导入）

以上接口无论「访问令牌保护」是否开启，都必须先配置并携带正确的访问令牌。

### [Content Provider](/app/src/main/java/io/legado/app/api/ReaderProvider.kt)


* 需声明`io.legado.READ_WRITE`权限
* `providerHost`为`包名.readerProvider`, 如`io.legado.app.release.readerProvider`,不同包的地址不同,防止冲突安装失败
* 以下出现的`providerHost`请自行替换

#### 插入单个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)

```
URL = content://providerHost/bookSource/insert
URL = content://providerHost/rssSource/insert
Method = insert
```

#### 插入多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/insert
URL = content://providerHost/rssSources/insert
Method = insert
```

#### 获取书源or订阅源

获取指定URL对应的书源信息。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSource/query?url=xxx
URL = content://providerHost/rssSource/query?url=xxx
Method = query
```

#### 获取所有书源or订阅源

获取APP内的所有订阅源。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/bookSources/query
URL = content://providerHost/rssSources/query
Method = query
```

#### 删除多个书源or订阅源

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/BookSource.kt)，**为数组格式**。

```
URL = content://providerHost/bookSources/delete
URL = content://providerHost/rssSources/delete
Method = delete
```

#### 插入书籍

创建`Key="json"`的`ContentValues`，内容为`JSON`字符串，  
格式参考[这个文件](/app/src/main/java/io/legado/app/data/entities/Book.kt)。

```
URL = content://providerHost/book/insert
Method = insert
```

#### 获取所有书籍

获取APP内的所有书籍。  
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/books/query
Method = query
```

#### 获取书籍章节列表

获取指定图书的章节列表。   
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/chapter/query?url=xxx
Method = query
```

#### 获取书籍内容

获取指定图书的第`index`章节的文本内容。     
用`Cursor.getString(0)`取出返回结果。

```
URL = content://providerHost/book/content/query?url=xxx&index=1
Method = query
```

#### 获取封面

```
URL = content://providerHost/book/cover/query?path=xxxx
Method = query
```
