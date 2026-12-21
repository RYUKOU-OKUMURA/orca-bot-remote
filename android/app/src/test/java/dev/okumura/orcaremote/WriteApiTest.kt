package dev.okumura.orcaremote

import androidx.lifecycle.SavedStateHandle
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WriteApiTest {
    @Test fun authenticatedBoardAndLegacyServer() {
        var exists = true
        withServer({ exchange ->
            assertEquals("/api/board", exchange.requestURI.path)
            assertEquals("Bearer mock-token", exchange.requestHeaders.getFirst("Authorization"))
            if (exists) exchange.reply(200, """{"updatedAt":1,"tasks":[]}""") else exchange.reply(404, "{}")
        }) { api ->
            assertEquals(BoardSnapshot(updatedAt = 1), api.board())
            exists = false
            assertNull(api.board())
        }
    }

    @Test
    fun healthChecksOnlyTheAuthenticatedHealthEndpoint() {
        val requests = mutableListOf<List<String>>()
        withServer({ exchange ->
            requests.add(listOf(exchange.requestMethod, exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization")))
            when (requests.size) {
                1 -> exchange.reply(200, """{"ok":true}""")
                2 -> exchange.reply(401, "{}")
                else -> exchange.reply(200, """{"ok":false}""")
            }
        }) { api ->
            api.health()
            assertEquals(ApiError.UNAUTHORIZED, failureFrom { api.health() })
            assertEquals(ApiError.RESPONSE, failureFrom { api.health() })
        }
        assertEquals(List(3) { listOf("GET", "/api/health", "Bearer mock-token") }, requests)
    }

    @Test
    fun onlyFailuresKnownToPrecedeDeliveryAreConnectionErrors() = runBlocking {
        val connection = requireNotNull(Connection.parse("https://example.com", "token"))
        for ((exception, expected) in listOf(
            ConnectException() to ApiError.CONNECTION,
            UnknownHostException() to ApiError.CONNECTION,
            NoRouteToHostException() to ApiError.CONNECTION,
            SocketTimeoutException() to ApiError.UNKNOWN_RESULT,
            EOFException() to ApiError.UNKNOWN_RESULT,
            IOException() to ApiError.UNKNOWN_RESULT,
        )) {
            val client = OrcaApi.writeClient.newBuilder().addInterceptor { throw exception }.build()
            val api = OrcaApi(connection, client)
            assertEquals(expected, failureFrom { api.sendMessage("bot", "chat", "一回だけ") })
        }
    }

    @Test
    fun writeEndpointsDecodeReceiptsAndSendOwnerText() {
        val routes = mapOf(
            "/api/bots/a%2Fb/chats" to (201 to """{"chatId":"new-id"}"""),
            "/api/bots/a%2Fb/chats/chat-id/messages" to (202 to """{"ok":true}"""),
            "/api/items/a%2Fb/7/answer" to (200 to """{"ok":true}"""),
        )
        val requests = mutableListOf<List<String>>()
        withServer({ exchange ->
            requests.add(listOf(
                exchange.requestMethod,
                exchange.requestURI.rawPath,
                exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestHeaders.getFirst("Content-Type"),
                exchange.requestBody.bufferedReader(Charsets.UTF_8).readText(),
            ))
            val (status, receipt) = routes.getValue(exchange.requestURI.rawPath)
            exchange.reply(status, receipt)
        }) { api ->
            val label = "公開する\n明日の9:00"
            assertEquals("new-id", api.startChat("a/b", label))
            api.sendMessage("a/b", "chat-id", label)
            api.answer("a/b", 7, label)
        }

        assertEquals(routes.keys.toList(), requests.map { it[1] })
        for ((method, _, bearer, contentType, body) in requests) {
            assertEquals("POST", method)
            assertEquals("Bearer mock-token", bearer)
            assertTrue(contentType.startsWith("application/json"))
            assertEquals("""{"text":"公開する\n明日の9:00"}""", body)
        }
    }

    @Test
    fun sidebarDecodesAndOldServersFallBack() {
        var status = 200
        withServer({ exchange ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/api/sidebar", exchange.requestURI.path)
            when (status) {
                200 -> exchange.reply(200, """{"folders":[{"id":"f","name":"F","botIds":["a"]}],"groups":[{"id":"g","name":"G"}],""" +
                    """"foldersAvailable":true,"groupsAvailable":false,"extra":1}""")
                else -> exchange.reply(status, "{}")
            }
        }) { api ->
            assertEquals(
                Sidebar(listOf(SidebarFolder("f", "F", listOf("a"))), listOf(GroupRef("g", "G")), foldersAvailable = true, groupsAvailable = false),
                api.sidebar(),
            )
            status = 404
            assertNull(api.sidebar())
            status = 502
            assertEquals(ApiError.ORCA, failureFrom { api.sidebar() })
        }
    }

    @Test
    fun groupMessagesRequireANumericRevision() {
        val rows = """"messages":[{"id":"m","role":"owner","author":"あなた","text":"q","createdAt":3},""" +
            """{"id":"reply/op","role":"bot","author":"A","text":"r","createdAt":3}],"hasEarlier":true"""
        val bodies = ArrayDeque(listOf(
            200 to """{"revision":4,$rows,"target":{"name":"朝会","members":[{"id":"a","name":"A"}],"replyTo":"全員が返信"}}""",
            200 to """{"revision":4,$rows,"target":{"name":"","members":[{"id":"a","name":"A"}],"replyTo":"メンションされたBotのみ"}}""",
            200 to """{"revision":4,$rows,"target":{"name":"朝会","members":[],"replyTo":"全員"}}""",
            200 to """{"revision":4,$rows,"target":{"name":"朝会","members":[{"id":"a","name":"A"}]}}""",
            200 to """{"revision":4,$rows,"target":"朝会"}""",
            200 to """{$rows}""", 200 to """{"revision":"4",$rows}""", 200 to """{"revision":0,$rows}""",
            200 to """{"revision":4.5,$rows}""", 200 to """{"revision":null,$rows}""", 200 to """{"revision":4}""",
            503 to "{}", 404 to "{}",
        ))
        withServer({ exchange ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/api/groups/g-1/messages", exchange.requestURI.path)
            assertNull(exchange.requestURI.query)
            val (status, body) = bodies.removeFirst()
            exchange.reply(status, body)
        }) { api ->
            val messages = listOf(GroupMessage("m", "owner", "あなた", "q", 3), GroupMessage("reply/op", "bot", "A", "r", 3))
            assertEquals(GroupMessages(4, messages, hasEarlier = true,
                target = GroupTarget("朝会", listOf(GroupMember("a", "A")), "全員が返信")), api.groupMessages("g-1"))
            assertNull(api.groupMessages("g-1").target) // A blank group name: the history reads, nothing is sendable.
            // A missing or unusable target leaves the history readable but gives nothing to send to.
            repeat(3) { assertEquals(GroupMessages(4, messages, hasEarlier = true), api.groupMessages("g-1")) }
            repeat(6) { assertEquals(ApiError.RESPONSE, failureFrom { api.groupMessages("g-1") }) }
            assertEquals(ApiError.WRITE_UNAVAILABLE, failureFrom { api.groupMessages("g-1") })
            assertEquals(ApiError.NOT_FOUND, failureFrom { api.groupMessages("g-1") })
        }
    }

    private val groupId = "12345678-abcd-1234-abcd-123456789abc"
    private val messageId = "87654321-dcba-4321-dcba-cba987654321"

    @Test
    fun groupSendPostsTheOperationOnceAndReportsEachOutcome() {
        val requests = mutableListOf<List<String>>()
        val replies = ArrayDeque(listOf(
            200 to """{"ok":true}""", 502 to """{"error":"unknown_result"}""", 502 to """{"error":"orca_failed"}""",
            400 to "{}", 404 to "{}", 409 to """{"error":"conflict"}""", 503 to "{}", 200 to "{}",
        ))
        withServer({ exchange ->
            requests.add(listOf(exchange.requestMethod, exchange.requestURI.path, exchange.requestBody.bufferedReader().readText()))
            val (status, body) = replies.removeFirst()
            exchange.reply(status, body)
        }) { api ->
            val op = GroupOperation(api.connection.url.toString(), groupId, messageId, " 全員へ\n ", 7, GroupTarget("朝会", listOf(GroupMember("a", "開発A"), GroupMember("b", "開発B")), "メンションされたBotのみ"))
            api.sendGroupMessage(op)
            for (expected in listOf(ApiError.UNKNOWN_RESULT, ApiError.WRITE_FAILED, ApiError.BAD_REQUEST,
                ApiError.NOT_FOUND, ApiError.CONFLICT, ApiError.WRITE_UNAVAILABLE, ApiError.UNKNOWN_RESULT)) {
                assertEquals(expected, failureFrom { api.sendGroupMessage(op) })
            }
            // Refused before any request leaves the phone.
            for (bad in listOf(op.copy(text = " "), op.copy(text = "x".repeat(10_001)), op.copy(revision = 0),
                op.copy(messageId = "not-a-uuid"), op.copy(connection = "https://other.example/"),
                // No target (a record from before targets) or an unusable one: nothing to address it to.
                op.copy(target = null), op.copy(target = op.target!!.copy(members = emptyList())), op.copy(target = op.target!!.copy(replyTo = " ")), op.copy(target = op.target!!.copy(name = " ")))) {
                assertEquals(ApiError.BAD_REQUEST, failureFrom { api.sendGroupMessage(bad) })
            }
        }
        assertEquals(listOf("POST", "/api/groups/$groupId/messages",
            """{"text":" 全員へ\n ","revision":7,"messageId":"$messageId","target":{"name":"朝会","members":[{"id":"a","name":"開発A"},{"id":"b","name":"開発B"}],"replyTo":"メンションされたBotのみ"}}"""), requests.first())
        assertEquals(8, requests.size)
        assertTrue(requests.all { it == requests.first() })
    }

    @Test
    fun droppedGroupSendIsUncertainAndNeverReplayed() {
        val calls = AtomicInteger()
        withServer({ exchange ->
            exchange.requestBody.readBytes()
            calls.incrementAndGet()
        }) { api ->
            val op = GroupOperation(api.connection.url.toString(), groupId, messageId, "一回だけ", 1, GroupTarget("朝会", listOf(GroupMember("a", "開発A"), GroupMember("b", "開発B")), "メンションされたBotのみ"))
            assertEquals(ApiError.UNKNOWN_RESULT, failureFrom { api.sendGroupMessage(op) })
        }
        assertEquals(1, calls.get())
    }

    @Test
    fun answerCarriesTheQuestionItWasShownFor() {
        assertEquals("""{"text":"はい","questionId":"e9"}""", apiJson.encodeToString(AnswerInput("はい", "e9")))
        assertEquals("""{"text":"はい"}""", apiJson.encodeToString(AnswerInput("はい")))
    }

    @Test
    fun errorCodesDistinguishRejectionFromUncertainDelivery() {
        assertEquals(ApiError.BAD_REQUEST, writeResponseError(400))
        assertEquals(ApiError.UNAUTHORIZED, writeResponseError(401))
        assertEquals(ApiError.CONFLICT, writeResponseError(409))
        assertEquals(ApiError.WRITE_UNAVAILABLE, writeResponseError(503))
        assertEquals(ApiError.UNKNOWN_RESULT, writeResponseError(408))
        assertEquals(ApiError.UNKNOWN_RESULT, writeResponseError(504))
        assertEquals(ApiError.UNKNOWN_RESULT, writeResponseError(502, """{"error":"unknown_result"}"""))
        assertEquals(ApiError.WRITE_FAILED, writeResponseError(502, """{"error":"orca_failed"}"""))
    }

    @Test
    fun droppedConnectionIsUncertainAndNeverReplayed() {
        val calls = AtomicInteger()
        withServer({ exchange ->
            exchange.requestBody.readBytes()
            calls.incrementAndGet()
        }) { api ->
            assertEquals(ApiError.UNKNOWN_RESULT, failureFrom { api.sendMessage("bot", "chat", "一回だけ") })
        }

        assertEquals(1, calls.get())
        assertFalse(OrcaApi.writeClient.retryOnConnectionFailure)
        assertTrue(writeBody("一回だけ").isOneShot())
    }

    @Test
    fun readTimeoutIsUncertainAndNeverReplayed() {
        val posts = AtomicInteger()
        val releaseResponse = CountDownLatch(1)
        val client = OrcaApi.writeClient.newBuilder().readTimeout(500, TimeUnit.MILLISECONDS).build()
        withServer({ exchange ->
            exchange.requestBody.readBytes()
            if (exchange.requestMethod == "POST" && posts.incrementAndGet() == 1) {
                releaseResponse.await(5, TimeUnit.SECONDS)
            } else {
                exchange.reply(202, """{"ok":true}""")
            }
        }, client) { api ->
            try {
                assertEquals(ApiError.UNKNOWN_RESULT, failureFrom { api.sendMessage("bot", "chat", "一回だけ") })
                assertEquals(1, posts.get())
            } finally {
                releaseResponse.countDown()
            }
        }
    }

    @Test
    fun retryAfterZeroDoesNotReplayPost() {
        val calls = AtomicInteger()
        withServer({ exchange ->
            exchange.requestBody.readBytes()
            if (calls.incrementAndGet() == 1) exchange.responseHeaders.set("Retry-After", "0")
            exchange.reply(503, """{"error":"write_unavailable"}""")
        }) { api ->
            assertEquals(ApiError.WRITE_UNAVAILABLE, failureFrom { api.answer("bot", 7, "はい") })
        }

        assertEquals(1, calls.get())
    }

    @Test
    fun unusableSuccessReceiptIsUncertain() {
        withServer({ it.reply(202, """{"ok":false}""") }) { api ->
            assertEquals(ApiError.UNKNOWN_RESULT, failureFrom { api.sendMessage("bot", "chat", "確認") })
        }
    }

    @Test
    fun commandCatalogUsesReadErrorsExceptForUnpairedHost() {
        val calls = AtomicInteger()
        withServer({ exchange ->
            if (calls.incrementAndGet() == 1) exchange.reply(200, """{"commands":[{"name":"compact","kind":"conversation"}],"skills":[{"name":"review"}],"options":{"model":{"choices":[{"value":"m","label":"Model M"}]}}}""")
            else exchange.reply(503, "{}")
        }) { api ->
            val catalog = api.commands("bot", "chat")
            assertEquals(SlashCommand("compact", kind = "conversation"), catalog.commands.single())
            assertEquals(ChatSkill("review"), catalog.skills.single())
            assertEquals(OptionChoice("m", "Model M"), catalog.options.model?.choices?.single())
            assertEquals(ApiError.WRITE_UNAVAILABLE, failureFrom { api.commands("bot", "chat") })
            assertEquals(ApiError.RESPONSE, failureFrom { api.bots() })
        }
    }

    @Test
    fun attachmentAndCommandWireFormat() {
        val requests = mutableListOf<Pair<String, String>>()
        var uploadHeaders = emptyList<String>()
        withServer({ e ->
            val path = e.requestURI.rawPath
            requests += (e.requestMethod + " " + path) to e.requestBody.bufferedReader().readText()
            when (path.substringAfterLast('/')) {
                "commands" -> e.reply(200, """{"commands":[],"skills":[]}""")
                "command" -> e.reply(200, """{"ok":true}""")
                "attachments" -> {
                    uploadHeaders = listOf("X-File-Name", "Content-Type", "Content-Length", "Authorization")
                        .map { e.requestHeaders.getFirst(it) }
                    e.reply(201, """{"path":"/store/file","name":"図 A+.txt","kind":"file","byteLength":3}""")
                }
                "messages" -> e.reply(202, """{"ok":true}""")
                else -> e.reply(201, """{"chatId":"new"}""")
            }
        }) { api ->
            api.commands("a/b", "chat")
            api.runCommand("a/b", "chat", "compact")
            api.runCommand("a/b", "chat", "model", "m")
            val receipt = api.uploadAttachment("a/b", "chat", "図 A+.txt", "text/plain", 3) { "abc".byteInputStream() }
            assertEquals(UploadedAttachment("/store/file", "図 A+.txt", "file", 3), receipt)
            val ref = listOf(AttachmentRef(receipt.path, receipt.name, receipt.kind))
            api.sendMessage("a/b", "chat", "確認", listOf(SkillRef("review", "/s")), ref)
            api.sendMessage("a/b", "chat", "", attachments = ref)
            assertEquals("new", api.startChat("a/b", "", listOf(InlineAttachment("図.txt", "text/plain", "YQ=="))))
        }
        val route = "/api/bots/a%2Fb/chats/chat"
        assertEquals(listOf("GET $route/commands", "POST $route/command", "POST $route/command",
            "POST $route/attachments", "POST $route/messages", "POST $route/messages", "POST /api/bots/a%2Fb/chats"),
            requests.map { it.first })
        assertEquals(listOf("%E5%9B%B3%20A%2B.txt", "text/plain", "3", "Bearer mock-token"), uploadHeaders)
        assertEquals(listOf("", """{"name":"compact"}""", """{"name":"model","argument":"m"}""", "abc",
            """{"text":"確認","skills":[{"name":"review","path":"/s"}],"attachments":[{"path":"/store/file","name":"図 A+.txt","kind":"file"}]}""",
            """{"text":"","attachments":[{"path":"/store/file","name":"図 A+.txt","kind":"file"}]}""",
            """{"text":"","inlineAttachments":[{"name":"図.txt","mimeType":"text/plain","contentBase64":"YQ=="}]}"""),
            requests.map { it.second })
    }

    @Test
    fun uploadErrorsDoNotReplayTheStream() {
        val calls = AtomicInteger()
        val opens = AtomicInteger()
        withServer({ e ->
            e.requestBody.readBytes()
            e.responseHeaders.set("Retry-After", "0")
            e.reply(if (calls.incrementAndGet() == 1) 400 else 503, "{}")
        }) { api ->
            for (expected in listOf(ApiError.BAD_REQUEST, ApiError.WRITE_UNAVAILABLE)) {
                assertEquals(expected, failureFrom {
                    api.uploadAttachment("bot", "chat", "a.txt", "text/plain", 1) {
                        opens.incrementAndGet()
                        "a".byteInputStream()
                    }
                })
            }
        }
        assertEquals(2, opens.get())
        assertEquals(2, calls.get())
    }

    @Test
    fun onlyRejectedMessageDiscardsUploadReferencesForManualRetry() {
        val uploads = AtomicInteger()
        val messages = mutableListOf<String>()
        val files = listOf(LocalAttachment("content://test/a", "a", null, 1))
        val state = SavedStateHandle(mapOf("attachments" to apiJson.encodeToString(files)))
        val draft = ChatDraft(state, AttachmentLimits.Conversation)
        withServer({ exchange ->
            val body = exchange.requestBody.bufferedReader().readText()
            if (exchange.requestURI.path.endsWith("/attachments")) {
                exchange.reply(201, """{"path":"/ref${uploads.incrementAndGet()}","kind":"file"}""")
            } else {
                messages += body
                when (messages.size) {
                    1 -> exchange.reply(503, "{}")
                    2 -> exchange.reply(400, "{}")
                    else -> exchange.reply(202, """{"ok":true}""")
                }
            }
        }) { api ->
            suspend fun send(chat: ChatDraft) = chat.sendMessage(api, "bot", "chat", "確認") { "a".byteInputStream() }
            assertEquals(ApiError.WRITE_UNAVAILABLE, failureFrom { send(draft) })
            assertEquals("/ref1", draft.attachments.single().uploaded?.path)
            assertEquals(ApiError.BAD_REQUEST, failureFrom { send(draft) })
            val restored = ChatDraft(state, AttachmentLimits.Conversation)
            assertEquals(files, restored.attachments)
            send(restored)
        }
        assertEquals(2, uploads.get())
        assertEquals(3, messages.size)
        assertEquals(messages[0], messages[1])
        assertTrue(messages[2].contains("\"path\":\"/ref2\""))
    }

    private val apkBytes = byteArrayOf(0, 1, 2, -1)
    private val release = AppRelease(42, "0.2.42",
        MessageDigest.getInstance("SHA-256").digest(apkBytes).toByteString().hex(), apkBytes.size.toLong())

    @Test
    fun updateEndpointsFetchMetadataAndWriteExactApkBytes() {
        val requests = mutableListOf<List<String>>()
        withDownload({ exchange ->
            requests += listOf(exchange.requestMethod, exchange.requestURI.path, exchange.requestHeaders.getFirst("Authorization"))
            if (exchange.requestURI.path == "/api/app") {
                exchange.reply(200, """{"app":${apiJson.encodeToString(release)}}""")
            } else {
                exchange.replyApk()
            }
        }) { api, file ->
            val latest = requireNotNull(api.latestApp())
            assertEquals(release, latest)
            var progress = 0L
            api.downloadApp(latest, file) { progress = it }
            assertEquals(latest.size, progress)
            assertArrayEquals(apkBytes, file.readBytes())
        }
        assertEquals(listOf(
            listOf("GET", "/api/app", "Bearer mock-token"),
            listOf("GET", "/api/app/apk", "Bearer mock-token"),
        ), requests)
    }

    @Test
    fun updateRejectsMismatchedContentLength() {
        withDownload({ it.replyApk() }) { api, file ->
            val failure = runCatching { api.downloadApp(release.copy(size = release.size + 1), file) {} }.exceptionOrNull()
            assertTrue(failure is InvalidAppDownload)
            assertEquals(0L, file.length())
        }
    }

    @Test
    fun updateRejectsOversizedChunkedBody() {
        withDownload({ it.replyApk(contentLength = 0) }) { api, file ->
            val failure = runCatching { api.downloadApp(release.copy(size = release.size - 1), file) {} }.exceptionOrNull()
            assertTrue(failure is InvalidAppDownload)
        }
    }

    @Test
    fun updateRejectsMismatchedSha256() {
        withDownload({ it.replyApk() }) { api, file ->
            val failure = runCatching { api.downloadApp(release.copy(sha256 = "0".repeat(64)), file) {} }.exceptionOrNull()
            assertTrue(failure is InvalidAppDownload)
        }
    }

    @Test
    fun updateDownloadDoesNotFollowRedirects() {
        val routes = mutableListOf<String>()
        withDownload({ exchange ->
            routes += exchange.requestURI.path
            if (exchange.requestURI.path == "/api/app/apk") {
                exchange.responseHeaders.set("Location", "/redirected")
                exchange.sendResponseHeaders(302, -1)
            } else exchange.replyApk()
        }) { api, file ->
            val failure = runCatching { api.downloadApp(release, file) {} }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(0L, file.length())
        }
        assertEquals(listOf("/api/app/apk"), routes)
    }

    @Test
    fun updateMetadataAllowsNullRelease() {
        withServer({ it.reply(200, """{"app":null}""") }) { api -> assertNull(api.latestApp()) }
    }

    @Test
    fun updateMetadataRejectsInvalidRelease() {
        val invalid = release.copy(versionCode = 0)
        withServer({ it.reply(200, """{"app":${apiJson.encodeToString(invalid)}}""") }) { api ->
            assertEquals(ApiError.RESPONSE, failureFrom { api.latestApp() })
        }
    }

    @Test(timeout = 5000)
    fun updateDownloadResumesWithRuntimeExceptionFromResponseHandler() {
        val failure = IllegalStateException("progress handler failed")
        withDownload({ it.replyApk() }) { api, file ->
            val actual = runCatching { api.downloadApp(release, file) { throw failure } }.exceptionOrNull()
            assertTrue(actual is IllegalStateException)
            assertEquals(failure.message, actual?.message)
        }
    }

    private fun HttpExchange.replyApk(contentLength: Long = apkBytes.size.toLong()) {
        sendResponseHeaders(200, contentLength)
        responseBody.write(apkBytes)
    }

    private fun withDownload(handle: (HttpExchange) -> Unit, test: suspend (OrcaApi, File) -> Unit) {
        val file = Files.createTempFile("orca-update-test-", ".apk")
        try {
            withServer(handle) { api -> test(api, file.toFile()) }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun modelOptionsAndTaskListFollowTheContract() {
        val task = """{"id":"t 1","title":"牛乳","note":null,"due":null,"done":false,"createdAt":1,"updatedAt":1,"doneAt":null}"""
        val requests = mutableListOf<String>()
        withServer({ e ->
            val body = e.requestBody.bufferedReader().readText()
            requests += "${e.requestMethod} ${e.requestURI.rawPath}${e.requestURI.rawQuery?.let { "?$it" }.orEmpty()} $body".trim()
            when ("${e.requestMethod} ${e.requestURI.rawPath}") {
                "GET /api/bots/a%2Fb/options" -> if (e.requestURI.rawQuery != null) e.reply(200, """{"agents":[{"id":"claude","label":"Claude","isDefault":true},{"id":"co dex","label":"Codex"}],"agent":"co dex","defaultAgent":"claude","models":[]}""") else e.reply(200, """{"models":[{"id":"m","label":"M","isDefault":true,"efforts":[{"value":"high","label":"高"}]}],"defaultModel":"m","defaultEffort":null}""")
                "POST /api/bots/a%2Fb/chats" -> e.reply(201, """{"chatId":"c"}""")
                "GET /api/tasks" -> e.reply(200, """{"tasks":[$task]}""")
                "POST /api/tasks" -> e.reply(201, """{"task":$task}""")
                "PATCH /api/tasks/t%201" -> e.reply(200, """{"task":${task.replace("\"done\":false", "\"done\":true")}}""")
                "DELETE /api/tasks/t%201" -> e.reply(200, """{"ok":true,"id":"t 1"}""")
                "PATCH /api/tasks/broken" -> e.reply(500, """{"error":"tasks_failed"}""")
                else -> e.reply(404, "{}")
            }
        }) { api ->
            val options = api.botOptions("a/b")
            assertEquals("m", options.defaultModel)
            assertEquals(listOf(OptionChoice("high", "高")), options.models.single().efforts)
            assertEquals("c", api.startChat("a/b", "頼む", model = "m", effort = "high"))
            assertEquals("c", api.startChat("a/b", "頼む", model = null, effort = "high"))
            val codex = api.botOptions("a/b", "co dex")
            assertEquals("co dex", codex.agent)
            assertEquals(emptyList<BotModelOption>(), codex.models)
            assertEquals("c", api.startChat("a/b", "頼む", agent = "co dex"))
            assertEquals("t 1", api.tasks().tasks.single().id)
            assertEquals("牛乳", api.createTask(NewTask("牛乳", due = "2026-12-01")).title)
            assertTrue(api.setTaskDone("t 1", true).done)
            api.editTask("t 1", TaskEdit("牛乳", null, null, null))
            api.editTask("t 1", TaskEdit("牛乳", null, null, "整体院発信"))
            api.setTaskDue("t 1", "2026-12-05")
            api.setTaskDue("t 1", null)
            assertEquals("牛乳", api.createTask(NewTask("牛乳", bot = "B")).title)
            api.deleteTask("t 1")
            assertEquals(ApiError.TASKS, failureFrom { api.setTaskDone("broken", false) })
            assertEquals(ApiError.NOT_FOUND, failureFrom { api.deleteTask("missing") })
        }
        assertEquals(listOf(
            "GET /api/bots/a%2Fb/options",
            """POST /api/bots/a%2Fb/chats {"text":"頼む","model":"m","effort":"high"}""",
            """POST /api/bots/a%2Fb/chats {"text":"頼む","effort":"high"}""",
            "GET /api/bots/a%2Fb/options?agent=co%20dex",
            """POST /api/bots/a%2Fb/chats {"text":"頼む","agent":"co dex"}""",
            "GET /api/tasks",
            """POST /api/tasks {"title":"牛乳","due":"2026-12-01"}""",
            """PATCH /api/tasks/t%201 {"done":true}""",
            """PATCH /api/tasks/t%201 {"title":"牛乳","note":null,"due":null,"bot":null}""",
            """PATCH /api/tasks/t%201 {"title":"牛乳","note":null,"due":null,"bot":"整体院発信"}""",
            """PATCH /api/tasks/t%201 {"due":"2026-12-05"}""",
            """PATCH /api/tasks/t%201 {"due":null}""",
            """POST /api/tasks {"title":"牛乳","bot":"B"}""",
            "DELETE /api/tasks/t%201",
            """PATCH /api/tasks/broken {"done":false}""",
            "DELETE /api/tasks/missing",
        ), requests)
    }

    private fun withServer(
        handle: (HttpExchange) -> Unit,
        client: OkHttpClient = OrcaApi.writeClient,
        test: suspend (OrcaApi) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newFixedThreadPool(2)
        server.executor = executor
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        try {
            val connection = requireNotNull(Connection.parse("http://127.0.0.1:${server.address.port}", "mock-token", allowLocalhost = true))
            runBlocking { test(OrcaApi(connection, client)) }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.reply(status: Int, json: String) {
        val data = json.toByteArray()
        sendResponseHeaders(status, data.size.toLong())
        responseBody.write(data)
    }

    private suspend fun failureFrom(action: suspend () -> Unit): ApiError {
        try {
            action()
        } catch (failure: ApiFailure) {
            return failure.error
        }
        error("Expected an API failure")
    }
}
