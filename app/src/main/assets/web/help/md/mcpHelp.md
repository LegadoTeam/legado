# MCP 书源开发工具

连接步骤见“我的”→“帮助”→“目录”→“MCP 服务”。请只连接可信客户端。书源、调试输出和 Cookie 可能包含敏感信息，覆盖或删除书源前请先备份。

## 管理书源

- `list_sources` 列出书源摘要，可用 `search` 按名称或 URL 筛选。
- 将摘要中的 `bookSourceUrl` 填入 `url`，调用 `get_source` 可读取完整的书源 JSON。纯 JS 书源的脚本在 `mainJs` 字段中。
- `save_source` 保存单个书源，同地址会覆盖。参数 `source` 接受 JS 脚本原文或声明式书源的 JSON 字符串。
- `delete_sources` 按 `urls` 数组删除一个或多个书源。

## 调试和校验

- `debug_source` 用 `url` 指定书源，用 `key` 传入搜索词或调试入口，返回逐步日志。
- `check_source` 按 `urls` 数组批量校验，每次最多 50 个书源。应用会保存校验结果和响应时间。
- `eval_js` 在应用内执行 `js` 脚本，返回求值结果和 `java.log` 输出。传入 `url` 可绑定已有书源，但不会自动运行其 `mainJs`。

这三个工具共用调试通道，请等当前操作结束后再调用下一个。要中止已启动的批量校验，请在手机的校验通知中取消。

## HTTP 日志

- `set_http_log_recording` 用 `enabled` 开关日志记录。应用会记住这个设置，关闭后保留已有记录。
- `get_http_logs` 列出最近的请求摘要，最多 50 条。
- `get_http_log` 按摘要中的 `id` 查看单条请求详情。

## Cookie

以下工具用 `url` 指定网址或域名。

- `get_cookies` 读取合并后的持久和会话 Cookie，结果未经脱敏。
- `set_cookie` 将 `cookie` 合并写入持久存储。同名的会话 Cookie 仍优先。
- `clear_cookies` 清除对应域名的持久、会话和 WebView Cookie，可能导致退出登录。

## 只读帮助资源

可通过 `legado://help/appHelp` 查阅连接步骤，通过 `legado://help/jsHelp` 查阅 JS 书源指南，通过 `legado://help/debugHelp` 查阅调试入口示例。
