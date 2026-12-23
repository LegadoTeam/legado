package io.legado.app.web

/**
 * Web 服务对外接口的单一事实来源（路由元数据）。
 *
 * 这里只描述“契约”：方法、路径、参数、鉴权、是否危险操作。
 * 实际执行仍由 [HttpServer] 分派；`ApiRoutesContractTest` 保证两边不漂移。
 * `GET /llms.txt` 由本表生成，方便 AI / 脚本发现可用接口。
 */
object ApiRoutes {

    enum class Method { GET, POST }

    /** 关闭统一登录时沿用的接口令牌保护范围。 */
    enum class Auth { NONE, TOKEN }

    data class Param(
        val name: String,
        val required: Boolean,
        val description: String,
    )

    data class Route(
        val method: Method,
        val path: String,
        val summary: String,
        val params: List<Param> = emptyList(),
        val auth: Auth = Auth.NONE,
        val dangerous: Boolean = false,
        val requiresDangerousOps: Boolean = false,
    )

    private fun required(name: String, description: String) = Param(name, true, description)

    private fun optional(name: String, description: String) = Param(name, false, description)

    private val sourceUrl = required("url", "书源地址，即 bookSourceUrl")

    val routes: List<Route> = listOf(
        // ---- 文档 ----
        Route(
            method = Method.GET,
            path = "/llms.txt",
            summary = "本文件：接口说明（纯文本）",
        ),

        // ---- 阅读 ----
        Route(
            method = Method.GET,
            path = "/getBookshelf",
            summary = "获取书架列表（含阅读进度）",
        ),
        Route(
            method = Method.GET,
            path = "/searchBook",
            summary = "多源搜索书籍（同步等待，超时返回部分结果）",
            params = listOf(
                required("key", "搜索关键词"),
                optional("limit", "返回条数上限，默认 100"),
                optional("timeoutSec", "超时秒数，默认 40，范围 10-120"),
                optional("threadCount", "并发书源数，默认 6，范围 1-16"),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getChapterList",
            summary = "获取某本书的目录",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.GET,
            path = "/refreshToc",
            summary = "刷新某本书的目录（走网络）",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.GET,
            path = "/getBookContent",
            summary = "获取章节正文",
            params = listOf(
                sourceUrl,
                required("index", "章节在目录中的下标"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/cover",
            summary = "获取封面图（PNG）",
            params = listOf(
                required("path", "书籍在设备上的封面路径"),
                optional("width", "期望宽度，默认 640"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/image",
            summary = "获取正文内图片",
            params = listOf(
                sourceUrl,
                optional("path", "图片原始地址或缓存路径"),
            ),
        ),
        Route(
            method = Method.GET,
            path = "/getReadConfig",
            summary = "获取网页阅读配置",
        ),
        Route(
            method = Method.POST,
            path = "/saveBook",
            summary = "加入书架 / 保存书籍信息",
            params = listOf(required("postData", "Book JSON")),
        ),
        Route(
            method = Method.POST,
            path = "/saveBookProgress",
            summary = "保存阅读进度",
            params = listOf(required("postData", "BookProgress JSON")),
        ),
        Route(
            method = Method.POST,
            path = "/deleteBook",
            summary = "从书架删除书籍",
            params = listOf(required("postData", "Book JSON")),
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/addLocalBook",
            summary = "导入本地书籍（multipart 文件）",
        ),
        Route(
            method = Method.POST,
            path = "/saveReadConfig",
            summary = "保存网页阅读配置",
            params = listOf(required("postData", "配置 JSON")),
        ),

        // ---- 书源 ----
        Route(
            method = Method.GET,
            path = "/getBookSources",
            summary = "获取全部书源",
        ),
        Route(
            method = Method.GET,
            path = "/getBookSource",
            summary = "获取单个书源",
            params = listOf(sourceUrl),
        ),
        Route(
            method = Method.POST,
            path = "/saveBookSource",
            summary = "保存单个书源",
            params = listOf(required("postData", "BookSource JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveBookSources",
            summary = "批量保存书源（导入）；mode=replace 为覆盖式导入",
            params = listOf(
                required("postData", "BookSource JSON 数组（请求体上限 32MB）"),
                optional(
                    "mode",
                    "（query 或表单字段，query 优先）merge（默认）或 replace（先清空再导入，需危险开关）"
                ),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveJsSource",
            summary = "保存纯 JavaScript 单文件书源",
            params = listOf(
                required("postData", "JS 脚本原文"),
                optional("openedSourceUrl", "正在编辑的书源地址，用于保留排序/分组"),
            ),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteBookSources",
            summary = "批量删除书源",
            params = listOf(required("postData", "BookSource JSON 数组")),
            auth = Auth.TOKEN,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.GET,
            path = "/getBookSourcesForManagement",
            summary = "获取书源管理页数据",
            params = listOf(optional("urls", "只取指定书源，逗号分隔")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/startBookSourceCheck",
            summary = "开始批量校验书源",
            params = listOf(required("postData", "StartRequest JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/stopBookSourceCheck",
            summary = "停止批量校验书源",
            params = listOf(required("postData", "StopRequest JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getBookSourceCheckStates",
            summary = "获取书源校验状态",
            auth = Auth.TOKEN,
        ),

        // ---- 订阅源 ----
        Route(
            method = Method.GET,
            path = "/getRssSources",
            summary = "获取全部订阅源",
        ),
        Route(
            method = Method.GET,
            path = "/getRssSource",
            summary = "获取单个订阅源",
            params = listOf(required("url", "订阅源地址")),
        ),
        Route(
            method = Method.POST,
            path = "/saveRssSource",
            summary = "保存单个订阅源",
            params = listOf(required("postData", "RssSource JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/saveRssSources",
            summary = "批量保存订阅源",
            params = listOf(required("postData", "RssSource JSON 数组")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteRssSources",
            summary = "批量删除订阅源",
            params = listOf(required("postData", "RssSource JSON 数组")),
            auth = Auth.TOKEN,
            dangerous = true,
            requiresDangerousOps = true,
        ),

        // ---- 替换规则 ----
        Route(
            method = Method.GET,
            path = "/getReplaceRules",
            summary = "获取全部替换规则",
        ),
        Route(
            method = Method.POST,
            path = "/saveReplaceRule",
            summary = "保存替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/deleteReplaceRule",
            summary = "删除替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.TOKEN,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/testReplaceRule",
            summary = "测试替换规则",
            params = listOf(required("postData", "ReplaceRule JSON")),
            auth = Auth.TOKEN,
        ),

        // ---- 调试 / 日志 ----
        Route(
            method = Method.GET,
            path = "/getHttpLogs",
            summary = "获取 HTTP 调试日志列表",
            params = listOf(optional("limit", "条数上限")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getHttpLog",
            summary = "获取单条 HTTP 调试日志",
            params = listOf(required("id", "日志 id")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/getJsSourceApiTokenRequired",
            summary = "查询当前书源接口是否要求令牌，响应头 X-Legado-Web-Login 表示是否启用统一登录",
        ),

        // ---- 评论 ----
        Route(
            method = Method.GET,
            path = "/getReviewSummary",
            summary = "书评摘要（参数沿用网页端）",
        ),
        Route(
            method = Method.GET,
            path = "/getReviewDetail",
            summary = "书评详情（参数沿用网页端）",
        ),
        Route(
            method = Method.GET,
            path = "/getReviewReplies",
            summary = "书评回复（参数沿用网页端）",
        ),
        Route(
            method = Method.POST,
            path = "/openLegacyReview",
            summary = "打开旧版评论会话",
            params = listOf(required("postData", "会话参数 JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/runLegacyReview",
            summary = "执行旧版评论操作",
            params = listOf(required("postData", "操作 JSON")),
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.GET,
            path = "/legacyReviewPage",
            summary = "旧版评论页面（HTML，非 JSON）",
        ),

        // ---- 备份 / 恢复 ----
        Route(
            method = Method.GET,
            path = "/backup",
            summary = "生成并下载备份（zip，必须带令牌）",
            auth = Auth.TOKEN,
        ),
        Route(
            method = Method.POST,
            path = "/restoreBackup",
            summary = "用上传的 zip 恢复备份（会先自动备份当前数据）",
            params = listOf(
                required("body", "application/octet-stream 的 zip 内容"),
                optional("restart", "（query）传 1 时尽力自动重启；应用在后台时不会重启"),
                optional("mode", "（query）lan（默认，与 /backup 一致）或 full（完整备份）"),
            ),
            auth = Auth.TOKEN,
            dangerous = true,
            requiresDangerousOps = true,
        ),
        Route(
            method = Method.POST,
            path = "/restoreBackupFromUrl",
            summary = "让设备从 URL 拉取 zip 并恢复（NAS 场景）",
            params = listOf(
                required(
                    "postData",
                    "{\"url\":\"http://.../backup.zip\",\"restart\":false,\"mode\":\"lan\"}"
                ),
            ),
            auth = Auth.TOKEN,
            dangerous = true,
            requiresDangerousOps = true,
        ),
    )

    private val byPath: Map<String, Route> = routes.associateBy { it.path }

    fun requiresToken(path: String): Boolean =
        byPath[path]?.auth == Auth.TOKEN

    fun requiresDangerousOps(path: String): Boolean =
        byPath[path]?.requiresDangerousOps == true

    fun renderLlmsTxt(loginEnabled: Boolean, tokenRequired: Boolean): String = buildString {
        appendLine("# 阅读（Legado）Web API")
        appendLine()
        appendLine("由 app 内路由表自动生成，与实际分派保持一致。")
        appendLine()
        appendLine("## 连接")
        appendLine("- 地址：http://<设备 IP>:<端口>（默认 1122，可在「设置 → 其它设置」修改）")
        appendLine("- 本文件：GET /llms.txt")
        appendLine()
        appendLine("## 认证")
        appendLine("- HTTP 明文传输，仅限可信网络。令牌请求头为 `x-legado-token: <令牌>`。")
        when {
            loginEnabled -> appendLine("- 已开启 Web 统一登录。所有接口均需登录会话或令牌。")
            tokenRequired -> appendLine("- 未开启 Web 统一登录。标有 `[token]` 的接口和 WebSocket 需要令牌。")
            else -> appendLine("- 未开启 Web 统一登录和访问令牌保护。")
        }
        appendLine("- 在「其它设置」复制当前访问令牌。自动令牌随 Web 或 MCP 启动轮换。")
        appendLine("- `[危险开关]`、覆盖导入与 `/backup` 必须显式带令牌，不能仅用会话。")
        appendLine()
        appendLine("## 请求约定")
        appendLine("- 写接口统一用 POST。多数接口为 `application/x-www-form-urlencoded`，JSON 放在 `postData` 字段")
        appendLine("- 例外：`/restoreBackup` 用 `application/octet-stream`（原始 zip）；`/addLocalBook` 用 multipart")
        appendLine("- 请求体上限：JSON 接口 32MB，`/addLocalBook` 512MB，`/saveJsSource` 1MiB，`/restoreBackup` 512MB")
        appendLine("- 带请求体时必须提供 `Content-Length`，不支持 `Transfer-Encoding`；超限或带请求体但缺少长度会被拒绝并关闭连接")
        appendLine("- 返回：`{\"isSuccess\":true,\"data\":...,\"errorMsg\":\"\"}`")
        appendLine()
        appendLine("## 典型流程")
        appendLine("### 搜书并加入书架")
        appendLine("1. `GET /searchBook?key=<关键词>&limit=20`，从 `data.books` 取一本书")
        appendLine("2. `POST /saveBook`，`postData` 传该书的 JSON")
        appendLine()
        appendLine("### 备份与恢复")
        appendLine("1. `GET /backup` 下载 zip（必须带令牌）")
        appendLine("2. `POST /restoreBackup?restart=1&mode=lan`（body 为 zip；后台不会自动重启）")
        appendLine("3. `/backup` 的 zip 只能用 `mode=lan`；`full` 仅用于应用内完整备份")
        appendLine()
        listOf(Method.GET, Method.POST).forEach { method ->
            appendLine("## ${method.name}")
            routes.filter { it.method == method }.forEach { route ->
                append("- `${route.path}` — ${route.summary}")
                if (!loginEnabled && tokenRequired && route.auth == Auth.TOKEN) append(" `[token]`")
                if (route.dangerous) append(" `[dangerous]`")
                if (route.requiresDangerousOps) append(" `[危险开关]`")
                appendLine()
                route.params.forEach { param ->
                    val flag = if (param.required) "必填" else "可选"
                    appendLine("  - `${param.name}`（$flag）：${param.description}")
                }
            }
            appendLine()
        }
        appendLine("## 危险操作")
        appendLine("- `[dangerous]` 接口会删除或覆盖数据，调用前请自行备份")
        appendLine("- 标 `[危险开关]` 的接口需要在「设置 → 其它设置 → 危险操作开关」里显式开启")
        appendLine("- 覆盖范围：恢复备份、批量删除书源/书籍/订阅源/替换规则、覆盖式导入（`mode=replace`）")
        appendLine("- 危险接口与 `/backup` 无论「访问令牌保护」是否开启，都必须携带令牌")
    }
}
