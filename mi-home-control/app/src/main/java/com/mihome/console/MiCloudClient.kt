package com.mihome.console

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/** 米家云侧的连接状态（独立于 HA 的 Status） */
enum class MiStatus { LOGGED_OUT, LOGGING_IN, ONLINE, ERROR }

/**
 * 小米云登录/请求异常。kind 供界面分流：
 * NEED_CAPTCHA → 展示验证码图片让用户输入；NEED_VERIFY → 引导浏览器二次验证后重试；
 * NEED_LOGIN → 凭据过期需手动重新登录。
 */
class MiAuthException(message: String, val kind: Kind) : Exception(message) {
    enum class Kind { WRONG_PASSWORD, NEED_CAPTCHA, NEED_VERIFY, NEED_LOGIN, REJECTED }
    var verifyUrl: String = ""
    fun withUrl(url: String): MiAuthException { verifyUrl = url; return this }
}

/**
 * 小米云直连客户端（零依赖，HttpURLConnection），协议照 hass-xiaomi-miot / micloud 移植：
 * - 账号密码登录（sid=xiaomiio 设备云 + sid=micoapi 小爱音箱，两次独立登录）；
 * - api.io.mi.com 的 RC4 签名请求（nonce/signed_nonce/rc4_hash__/signature）；
 * - 设备列表 / miotspec 属性读写 / action / 老设备 batchdevicedatas；
 * - 小爱音箱 mina 接口（raw 模式，不签名不加密）。
 * 所有方法阻塞，必须在 worker 线程调用。
 */
class MiCloudClient(val region: String) {

    companion object {
        private const val ACCOUNT_BASE = "https://account.xiaomi.com"
        private const val SPEC_BASE = "https://miot-spec.org"
        private const val MINA_BASE = "https://api2.mina.mi.com"
        private const val UA_FMT = "Android-7.1.1-1.0.0-ONEPLUS A3010-136-%s APP/xiaomi.smarthome APPV/62830"

        fun apiBase(region: String): String =
            if (region.isBlank() || region == "cn") "https://api.io.mi.com" else "https://$region.api.io.mi.com"
    }

    // ---------- 登录态（xiaomiio 主会话） ----------
    var userId = ""
    var serviceToken = ""
    var ssecurity = ""
    var passToken = ""
    var deviceId = MiCrypto.randomId()

    // ---------- 登录态（micoapi 小爱会话） ----------
    var minaOk = false
        private set
    var minaError = ""
        private set
    private var minaServiceToken = ""
    private var minaUserId = ""
    private var minaPassToken = ""

    private var username = ""
    private var password = ""

    // 账号域 cookies 跨请求累积（passToken 自动续期的关键）
    private val accountCookies = mutableMapOf<String, String>()
    private val minaAccountCookies = mutableMapOf<String, String>()
    private var captchaIck: String? = null

    /** 最近一次拉取的验证码图片原始字节（jpeg/png），供界面展示 */
    var captchaImage: ByteArray? = null
        private set

    val useragent: String get() = UA_FMT.format(deviceId)

    fun isLoggedIn(): Boolean = serviceToken.isNotEmpty() && userId.isNotEmpty() && ssecurity.isNotEmpty()
    fun canRelogin(): Boolean = password.isNotEmpty()

    // ---------- 登录 ----------

    /**
     * 账号密码登录。验证码流程：第一次抛 NEED_CAPTCHA（captchaImage 已就绪），
     * 界面让用户输入后携带 captcha 重调本方法；二次验证：抛 NEED_VERIFY（verifyUrl），
     * 用户在浏览器完成后重调（已带 passToken/identity cookies，通常可直接通过）。
     * 主会话成功后小爱会话尽力登录；若小爱也要验证码则同样抛给界面（主会话下次会静默通过）。
     */
    fun login(user: String, pass: String, captcha: String? = null) {
        username = user
        password = pass
        captchaImage = null
        try {
            val main = loginSid("xiaomiio", user, pass, captcha, accountCookies)
            userId = main.userId
            serviceToken = main.serviceToken
            ssecurity = main.ssecurity
            passToken = main.passToken
        } catch (e: MiAuthException) {
            throw e
        }
        try {
            val mina = loginSid("micoapi", user, pass, null, minaAccountCookies)
            minaServiceToken = mina.serviceToken
            minaUserId = mina.userId
            minaPassToken = mina.passToken
            minaOk = true
            minaError = ""
        } catch (e: MiAuthException) {
            if (e.kind == MiAuthException.Kind.NEED_CAPTCHA || e.kind == MiAuthException.Kind.NEED_VERIFY) throw e
            minaOk = false
            minaError = e.message ?: "小爱登录失败"
        }
    }

    private class SidSession {
        var userId = ""
        var serviceToken = ""
        var ssecurity = ""
        var passToken = ""
    }

    private fun loginSid(sid: String, user: String, pass: String, captcha: String?, cookies: MutableMap<String, String>): SidSession {
        val sess = SidSession()
        cookies["sdkVersion"] = "3.8.6"
        cookies["deviceId"] = deviceId

        // step1：预检，取 _sign/qs/callback；带有效 passToken 时直接返回 location + ssecurity
        val auth = accountJson("GET", "/pass/serviceLogin?sid=$sid&_json=true", null, cookies)
        if (auth.optInt("code", -1) == 0) {
            sess.userId = auth.optString("userId", sess.userId)
            sess.ssecurity = auth.optString("ssecurity", sess.ssecurity)
            sess.passToken = auth.optString("passToken", sess.passToken)
        }
        var location = auth.optString("location")

        if (location.isBlank()) {
            // step2：账号密码
            val post = linkedMapOf(
                "user" to user,
                "hash" to MiCrypto.md5Upper(pass),
                "callback" to auth.optString("callback"),
                "sid" to sid,
                "qs" to auth.optString("qs"),
                "_sign" to auth.optString("_sign")
            )
            var query = "_json=true"
            if (captcha != null) {
                post["captCode"] = captcha
                query = "_json=true&_dc=${System.currentTimeMillis()}"
            }
            val resp = accountJson("POST", "/pass/serviceLoginAuth2?$query", post, cookies)
            location = resp.optString("location")
            if (location.isNotBlank()) {
                sess.userId = resp.optString("userId")
                sess.ssecurity = resp.optString("ssecurity")
                sess.passToken = resp.optString("passToken")
                if (sid != "xiaomiio") {
                    // micoapi 的 sts 需要 clientSign = base64(sha1("nonce={nonce}&{ssecurity}"))
                    val sign = "nonce=${resp.optString("nonce")}&${resp.optString("ssecurity")}"
                    val b64 = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest(sign.toByteArray(Charsets.UTF_8))
                    )
                    location += "&clientSign=" + urlEncode(b64)
                }
            } else if (resp.has("notificationUrl")) {
                throw MiAuthException("需要二次验证", MiAuthException.Kind.NEED_VERIFY)
                    .withUrl(absolutize(resp.optString("notificationUrl")))
            } else if (resp.has("captchaUrl")) {
                fetchCaptcha(absolutize(resp.optString("captchaUrl")), cookies)
                val rejected = resp.optInt("code", 0) == 87001
                throw MiAuthException(if (rejected) "验证码不正确，请重新输入" else "需要输入验证码", MiAuthException.Kind.NEED_CAPTCHA)
            } else {
                val code = resp.optInt("code", 0)
                val desc = resp.optString("desc").ifBlank { resp.optString("message") }
                throw when (code) {
                    70016, 20003, 70002 -> MiAuthException("账号或密码不正确（$code）", MiAuthException.Kind.WRONG_PASSWORD)
                    81003 -> MiAuthException("需要二次验证", MiAuthException.Kind.NEED_VERIFY)
                    else -> MiAuthException("登录失败（$code $desc）", MiAuthException.Kind.REJECTED)
                }
            }
        }

        // step3：访问 location（sts），从响应 cookies 里取 serviceToken / userId
        val res = accountCall("GET", location, null, cookies)
        sess.serviceToken = cookies["serviceToken"] ?: ""
        cookies["userId"]?.let { if (it.isNotBlank()) sess.userId = it }
        if (sess.serviceToken.isBlank()) {
            if (res.code == 401) throw MiAuthException("登录被拒绝（STS 401）", MiAuthException.Kind.REJECTED)
            throw MiAuthException("登录未完成：未取得 serviceToken（HTTP ${res.code}）", MiAuthException.Kind.REJECTED)
        }
        return sess
    }

    private fun fetchCaptcha(url: String, cookies: MutableMap<String, String>) {
        val res = httpOnce("GET", url, null, mapOf("User-Agent" to useragent), cookieHeaderValue(cookies))
        mergeSetCookies(res, cookies)
        captchaIck = cookies["ick"]
        captchaImage = res.bytes
    }

    private fun absolutize(url: String): String =
        if (url.startsWith("http")) url else ACCOUNT_BASE + url

    // ---------- 凭据序列化（Keystore 加密持久化用） ----------

    fun credJson(includePassword: Boolean): String = JSONObject()
        .put("userId", userId)
        .put("serviceToken", serviceToken)
        .put("ssecurity", ssecurity)
        .put("passToken", passToken)
        .put("deviceId", deviceId)
        .put("minaUserId", minaUserId)
        .put("minaServiceToken", minaServiceToken)
        .put("minaPassToken", minaPassToken)
        .put("minaOk", minaOk)
        .put("region", region)
        .put("password", if (includePassword) password else "")
        .toString()

    fun restore(json: JSONObject) {
        userId = json.optString("userId")
        serviceToken = json.optString("serviceToken")
        ssecurity = json.optString("ssecurity")
        passToken = json.optString("passToken")
        json.optString("deviceId").takeIf { it.isNotEmpty() }?.let { deviceId = it }
        minaUserId = json.optString("minaUserId")
        minaServiceToken = json.optString("minaServiceToken")
        minaPassToken = json.optString("minaPassToken")
        minaOk = json.optBoolean("minaOk", false)
        password = json.optString("password") ?: ""
        if (passToken.isNotEmpty()) {
            accountCookies["passToken"] = passToken
            accountCookies["userId"] = userId
        }
        if (minaPassToken.isNotEmpty()) {
            minaAccountCookies["passToken"] = minaPassToken
            minaAccountCookies["userId"] = minaUserId
        }
    }

    // ---------- RC4 签名 API（api.io.mi.com/app/*） ----------

    /**
     * 签名请求并返回完整响应 JSON。签名顺序与 Python 实现严格一致：
     * rc4_hash__ 对明文参数签名 → data/rc4_hash__ 值加密 → signature 对密文参数签名。
     * token 失效时（code 2/3、auth err、invalid signature、SERVICETOKEN_EXPIRED）
     * 若存有密码则静默重登一次并重放。
     */
    private fun signedApi(api: String, payload: JSONObject, allowRetry: Boolean = true): JSONObject {
        if (!isLoggedIn()) throw MiAuthException("未登录", MiAuthException.Kind.NEED_LOGIN)
        val url = apiBase(region) + "/app/" + api
        val nonce = MiCrypto.genNonce()
        val sn = MiCrypto.signedNonce(ssecurity, nonce)
        val plain = linkedMapOf("data" to payload.toString())
        val enc = LinkedHashMap<String, String>()
        enc["data"] = MiCrypto.encryptData(sn, plain["data"] ?: "")
        enc["rc4_hash__"] = MiCrypto.encryptData(sn, MiCrypto.sha1Sign("POST", url, plain, sn))
        enc["signature"] = MiCrypto.sha1Sign("POST", url, enc, sn)
        enc["ssecurity"] = ssecurity
        enc["_nonce"] = nonce
        val body = enc.entries.joinToString("&") { urlEncode(it.key) + "=" + urlEncode(it.value) }
        val text = httpOnce("POST", url, body, rc4Headers(), cookieHeaderValue(apiCookies(userId, serviceToken))).text()

        val json: JSONObject? = try {
            JSONObject(text)
        } catch (e: Exception) {
            try {
                JSONObject(String(MiCrypto.decryptData(sn, text), Charsets.UTF_8))
            } catch (e2: Exception) {
                null
            }
        }
        if (json == null) throw IllegalStateException("米家接口响应异常：${text.take(120)}")
        val code = json.optInt("code", -1)
        if (code == 0) return json
        val msg = json.optString("message")
        val authFail = code == 2 || code == 3 || msg.contains("auth err") ||
            msg.contains("invalid signature", true) || msg.contains("SERVICETOKEN_EXPIRED")
        if (authFail && allowRetry && canRelogin()) {
            login(username, password)
            return signedApi(api, payload, allowRetry = false)
        }
        throw IllegalStateException("米家接口错误（$code $msg）")
    }

    private fun rc4Headers(): Map<String, String> = mapOf(
        "X-XIAOMI-PROTOCAL-FLAG-CLI" to "PROTOCAL-HTTP2",
        "Content-Type" to "application/x-www-form-urlencoded",
        "User-Agent" to useragent,
        "MIOT-ENCRYPT-ALGORITHM" to "ENCRYPT-RC4",
        "Accept-Encoding" to "identity"
    )

    private fun apiCookies(uid: String, token: String): Map<String, String> = mapOf(
        "userId" to uid,
        "yetAnotherServiceToken" to token,
        "serviceToken" to token,
        "locale" to "zh_CN",
        "timezone" to "GMT+08:00",
        "is_daylight" to "0",
        "dst_offset" to "0",
        "channel" to "MI_APP_STORE"
    )

    /** 设备列表（含 miIO token / urn / 房间 / 在线状态） */
    fun deviceList(): JSONArray {
        val payload = JSONObject()
            .put("getVirtualModel", true)
            .put("getHuamiDevices", 1)
            .put("get_split_device", false)
            .put("support_smart_home", true)
        val resp = signedApi("home/device_list", payload)
        return resp.optJSONObject("result")?.optJSONArray("list") ?: JSONArray()
    }

    /** 批量读属性，params=[{did,siid,piid}]，返回 result 数组 */
    fun propGet(params: JSONArray): JSONArray {
        val resp = signedApi("miotspec/prop/get", JSONObject().put("params", params))
        return resp.optJSONArray("result") ?: JSONArray()
    }

    /** 批量写属性，params=[{did,siid,piid,value}]，返回完整响应（逐项 code 在 result 里） */
    fun propSet(params: JSONArray): JSONObject {
        return signedApi("miotspec/prop/set", JSONObject().put("params", params))
    }

    /** 执行 action，返回 result 第一项 */
    fun doAction(did: String, siid: Int, aiid: Int, ins: JSONArray): JSONObject {
        val item = JSONObject().put("did", did).put("siid", siid).put("aiid", aiid).put("in", ins)
        val resp = signedApi("miotspec/action", JSONObject().put("params", JSONArray().put(item)))
        return resp.optJSONArray("result")?.optJSONObject(0) ?: JSONObject()
    }

    /** 老设备（无 miot spec）云端状态：entries=[{did,props:["prop.xxx",...]}]，返回 {did:{prop:value}} */
    fun batchDeviceDatas(entries: JSONArray): JSONObject {
        val resp = signedApi("device/batchdevicedatas", JSONObject().put("params", entries))
        return resp.optJSONObject("result") ?: JSONObject()
    }

    // ---------- 小爱音箱（mina，raw 模式） ----------

    private fun minaHeaders(): Map<String, String> = mapOf(
        "Content-Type" to "application/x-www-form-urlencoded",
        "User-Agent" to useragent
    )

    private fun minaCookies(): String = cookieHeaderValue(apiCookies(minaUserId, minaServiceToken)) ?: ""

    fun minaDeviceList(): JSONArray {
        val res = httpOnce("GET", "$MINA_BASE/admin/v2/device_list?presence=false&master=false", null, minaHeaders(), minaCookies())
        val resp = JSONObject(res.text())
        return resp.optJSONArray("data") ?: JSONArray()
    }

    /** path=mediaplayer，method=player_get_play_status / player_play_url / player_pause / player_set_volume 等 */
    fun minaUbus(deviceId: String, path: String, method: String, message: String): JSONObject {
        val body = "deviceId=${urlEncode(deviceId)}&path=${urlEncode(path)}&method=${urlEncode(method)}&message=${urlEncode(message)}"
        val res = httpOnce("POST", "$MINA_BASE/remote/ubus", body, minaHeaders(), minaCookies())
        return JSONObject(res.text())
    }

    // ---------- HTTP 基础（手动重定向 + Set-Cookie 合并） ----------

    private class HttpResult(val code: Int, val headers: Map<String, List<String>>, val bytes: ByteArray) {
        fun text(): String = String(bytes, Charsets.UTF_8)
    }

    private fun httpOnce(method: String, url: String, body: String?, headers: Map<String, String>, cookieHeader: String?): HttpResult {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 15000
            conn.instanceFollowRedirects = false
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (cookieHeader != null) conn.setRequestProperty("Cookie", cookieHeader)
            if (body != null) {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.readBytes() ?: ByteArray(0)
            @Suppress("UNCHECKED_CAST")
            val headerFields = (conn.headerFields ?: emptyMap<String, List<String>>()) as Map<String, List<String>>
            return HttpResult(code, headerFields, bytes)
        } finally {
            conn.disconnect()
        }
    }

    /** 账号域请求：跟随重定向并全程合并 Set-Cookie，返回最终 JSON（容错） */
    private fun accountCall(method: String, url: String, form: LinkedHashMap<String, String>?, cookies: MutableMap<String, String>): HttpResult {
        val headers = mutableMapOf("User-Agent" to useragent)
        val body = form?.entries?.joinToString("&") { urlEncode(it.key) + "=" + urlEncode(it.value) }
        if (body != null) headers["Content-Type"] = "application/x-www-form-urlencoded"
        var current = url
        var hop = 0
        while (hop < 6) {
            val res = httpOnce(method, current, body, headers, cookieHeaderValue(cookies))
            mergeSetCookies(res, cookies)
            if (res.code in 300..399) {
                val loc = res.headers.entries.firstOrNull { it.key.equals("Location", true) }?.value?.firstOrNull()
                    ?: return res
                current = java.net.URL(URL(current), loc).toString()
                hop++
                continue
            }
            return res
        }
        return HttpResult(508, emptyMap(), ByteArray(0))
    }

    private fun accountJson(method: String, url: String, form: LinkedHashMap<String, String>?, cookies: MutableMap<String, String>): JSONObject {
        val res = accountCall(method, url, form, cookies)
        val text = res.text().replace("&&&START&&&", "")
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            JSONObject().put("code", res.code).put("message", "响应异常：${text.take(120)}")
        }
    }

    private fun mergeSetCookies(result: HttpResult, sink: MutableMap<String, String>) {
        result.headers.forEach { (name, values) ->
            if (name.equals("Set-Cookie", ignoreCase = true)) {
                values.forEach { raw ->
                    val first = raw.split(";").firstOrNull() ?: return@forEach
                    val idx = first.indexOf('=')
                    if (idx > 0) {
                        sink[first.substring(0, idx).trim()] = first.substring(idx + 1).trim()
                    }
                }
            }
        }
    }

    private fun cookieHeaderValue(map: Map<String, String>): String? =
        if (map.isEmpty()) null else map.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, "UTF-8")
}
