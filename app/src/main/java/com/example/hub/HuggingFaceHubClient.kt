package com.example.hub

import android.net.Uri
import android.util.Base64
import com.example.data.local.ModelRoleSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

data class HubModelFile(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String?,
    val quantization: String,
    val downloadUrl: String,
    val splitIndex: Int? = null,
    val splitTotal: Int? = null
)

data class HubRepoItem(
    val repoId: String,
    val displayName: String,
    val author: String,
    val downloads: Int,
    val likes: Int,
    val isGated: Boolean,
    val roleSlot: ModelRoleSlot,
    val summary: String,
    val recommendedFile: HubModelFile? = null,
    val files: List<HubModelFile> = emptyList()
)

data class PkceAuthRequest(
    val authorizeUrl: String,
    val codeVerifier: String,
    val state: String
)

sealed class HubApiResult<out T> {
    data class Success<T>(val data: T) : HubApiResult<T>()
    data class GatedRepoError(val repoId: String, val licenseUrl: String) : HubApiResult<Nothing>()
    data class NetworkError(val message: String) : HubApiResult<Nothing>()
}

/**
 * Client for Hugging Face Hub REST API + OAuth 2.0 PKCE + Personal Access Token validation.
 * Only communicates with `huggingface.co` over HTTPS with redirects disabled so Bearer tokens
 * and OAuth credentials are never forwarded cross-origin (H16). Never logs tokens.
 */
class HuggingFaceHubClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
) {

    /**
     * Curated ungated Reply GGUF recommendations.
     * Note (H13): `sha256` is null here because curated cards are static; live `fetchRepoFiles`
     * attaches LFS SHA-256 digests when online, and ModelDownloadManager always verifies exact
     * length (when known) plus binary GGUF/CACT magic headers.
     */
    val curatedStarterAndRecommended: List<HubRepoItem> = listOf(
        HubRepoItem(
            repoId = "HuggingFaceTB/SmolLM2-360M-Instruct-GGUF",
            displayName = "SmolLM2 360M Instruct (Recommended)",
            author = "HuggingFaceTB",
            downloads = 185000,
            likes = 920,
            isGated = false,
            roleSlot = ModelRoleSlot.REPLY,
            summary = "Primary recommended Reply model (~386 MB Q8_0). Fast download, instant warmup, ungated.",
            recommendedFile = HubModelFile(
                fileName = "smollm2-360m-instruct-q8_0.gguf",
                sizeBytes = 386_400_000L,
                sha256 = null,
                quantization = "Q8_0",
                downloadUrl = "https://huggingface.co/HuggingFaceTB/SmolLM2-360M-Instruct-GGUF/resolve/main/smollm2-360m-instruct-q8_0.gguf"
            )
        ),
        HubRepoItem(
            repoId = "Qwen/Qwen2.5-1.5B-Instruct-GGUF",
            displayName = "Qwen 2.5 1.5B Instruct",
            author = "Qwen",
            downloads = 412000,
            likes = 1480,
            isGated = false,
            roleSlot = ModelRoleSlot.REPLY,
            summary = "Strong reasoning, coding, and summarization in ~1.0 GB Q4_K_M quantization (ungated).",
            recommendedFile = HubModelFile(
                fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
                sizeBytes = 1_040_000_000L,
                sha256 = null,
                quantization = "Q4_K_M",
                downloadUrl = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/qwen2.5-1.5b-instruct-q4_k_m.gguf"
            )
        ),
        HubRepoItem(
            repoId = "bartowski/Llama-3.2-1B-Instruct-GGUF",
            displayName = "Llama 3.2 1B Instruct (Ungated Community)",
            author = "bartowski",
            downloads = 328000,
            likes = 1120,
            isGated = false,
            roleSlot = ModelRoleSlot.REPLY,
            summary = "Ungated community GGUF of Llama 3.2 1B Instruct (~808 MB Q4_K_M) for fast mobile chat.",
            recommendedFile = HubModelFile(
                fileName = "Llama-3.2-1B-Instruct-Q4_K_M.gguf",
                sizeBytes = 808_000_000L,
                sha256 = null,
                quantization = "Q4_K_M",
                downloadUrl = "https://huggingface.co/bartowski/Llama-3.2-1B-Instruct-GGUF/resolve/main/Llama-3.2-1B-Instruct-Q4_K_M.gguf"
            )
        ),
        HubRepoItem(
            repoId = "bartowski/gemma-2-2b-it-GGUF",
            displayName = "Gemma 2 2B Instruct (Ungated Community)",
            author = "bartowski",
            downloads = 264000,
            likes = 890,
            isGated = false,
            roleSlot = ModelRoleSlot.REPLY,
            summary = "High-quality 2B conversational model (~1.6 GB Q4_K_M) for 6 GB+ RAM phones.",
            recommendedFile = HubModelFile(
                fileName = "gemma-2-2b-it-Q4_K_M.gguf",
                sizeBytes = 1_630_000_000L,
                sha256 = null,
                quantization = "Q4_K_M",
                downloadUrl = "https://huggingface.co/bartowski/gemma-2-2b-it-GGUF/resolve/main/gemma-2-2b-it-Q4_K_M.gguf"
            )
        )
    )

    private fun readBodyLimited(body: ResponseBody?, maxBytes: Int = MAX_JSON_BYTES): String {
        if (body == null) return ""
        body.byteStream().use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = stream.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    throw IllegalStateException("Response exceeded ${maxBytes / 1024} KB limit")
                }
                out.write(buf, 0, read)
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun safeBearerHeader(token: String?): String? {
        val t = token?.trim() ?: return null
        if (t.isEmpty() || t.any { it.code < 0x21 || it.code > 0x7E }) return null
        return "Bearer $t"
    }

    fun buildOAuthPkceRequest(
        clientId: String,
        redirectUri: String = REDIRECT_URI
    ): PkceAuthRequest {
        val random = SecureRandom()
        val verifierBytes = ByteArray(32)
        random.nextBytes(verifierBytes)
        val codeVerifier = Base64.encodeToString(
            verifierBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val stateBytes = ByteArray(16)
        random.nextBytes(stateBytes)
        val state = Base64.encodeToString(
            stateBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        val codeChallenge = Base64.encodeToString(
            digest,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val url = Uri.parse("https://huggingface.co/oauth/authorize")
            .buildUpon()
            .appendQueryParameter("client_id", clientId.trim())
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", "openid profile read-repos")
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
            .toString()

        return PkceAuthRequest(
            authorizeUrl = url,
            codeVerifier = codeVerifier,
            state = state
        )
    }

    suspend fun exchangeAuthorizationCode(
        clientId: String,
        code: String,
        codeVerifier: String,
        redirectUri: String = REDIRECT_URI
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val form = FormBody.Builder()
                .add("grant_type", "authorization_code")
                .add("client_id", clientId.trim())
                .add("code", code.trim())
                .add("redirect_uri", redirectUri)
                .add("code_verifier", codeVerifier)
                .build()

            val req = Request.Builder()
                .url("https://huggingface.co/oauth/token")
                .post(form)
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val bodyStr = readBodyLimited(resp.body)
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("OAuth token exchange failed (HTTP ${resp.code})")
                    )
                }
                val json = JSONObject(bodyStr)
                val accessToken = json.optStringOrNull("access_token") ?: ""
                if (accessToken.isBlank()) {
                    Result.failure(IllegalStateException("Missing access_token in OAuth response"))
                } else {
                    Result.success(accessToken)
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun verifyTokenWhoAmI(token: String): Result<String> = withContext(Dispatchers.IO) {
        val header = safeBearerHeader(token)
            ?: return@withContext Result.failure(
                IllegalArgumentException("Token contains invalid or blank characters.")
            )
        try {
            val req = Request.Builder()
                .url("https://huggingface.co/api/whoami-v2")
                .header("Authorization", header)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException("Invalid token (HTTP ${resp.code})")
                    )
                }
                val json = JSONObject(readBodyLimited(resp.body).ifBlank { "{}" })
                val name = json.optStringOrNull("name") ?: "hf_user"
                Result.success(name)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun searchHubModels(
        query: String,
        isTaskSpeechTab: Boolean,
        bearerToken: String? = null
    ): HubApiResult<List<HubRepoItem>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        try {
            val urlBuilder = HttpUrl.Builder()
                .scheme("https")
                .host("huggingface.co")
                .addPathSegments("api/models")
                .addQueryParameter("sort", "downloads")
                .addQueryParameter("direction", "-1")
                .addQueryParameter("limit", "25")

            if (isTaskSpeechTab) {
                urlBuilder.addQueryParameter(
                    "search",
                    cleanQuery.ifBlank { "Cactus-Compute" }
                )
            } else {
                urlBuilder.addQueryParameter("filter", "gguf")
                if (cleanQuery.isNotBlank()) {
                    urlBuilder.addQueryParameter("search", cleanQuery)
                }
            }

            val reqBuilder = Request.Builder().url(urlBuilder.build()).get()
            safeBearerHeader(bearerToken)?.let { reqBuilder.header("Authorization", it) }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                // H10: Search endpoint 401/403 is an auth error, not a gated repository.
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext HubApiResult.NetworkError(
                        "Hugging Face rejected authorization (HTTP ${resp.code}). Check your token in Auth settings."
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext HubApiResult.NetworkError("Hub API returned HTTP ${resp.code}")
                }
                val body = readBodyLimited(resp.body).ifBlank { "[]" }
                HubApiResult.Success(parseModelsJsonArray(body, isTaskSpeechTab))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // H11: Do not disguise API/JSON failures as an empty Success result.
            HubApiResult.NetworkError(e.message ?: "Unable to search Hugging Face Hub.")
        }
    }

    suspend fun fetchRepoFiles(
        repoId: String,
        bearerToken: String? = null
    ): HubApiResult<List<HubModelFile>> = withContext(Dispatchers.IO) {
        val cleanRepo = parseOwnerRepo(repoId)
            ?: return@withContext HubApiResult.NetworkError(
                "Invalid Hugging Face repository ID. Expected format: owner/repo"
            )
        val (owner, repo) = cleanRepo.split("/", limit = 2)
        try {
            val apiUrl = HttpUrl.Builder()
                .scheme("https")
                .host("huggingface.co")
                .addPathSegments("api/models")
                .addPathSegment(owner)
                .addPathSegment(repo)
                .addPathSegments("tree/main")
                .addQueryParameter("recursive", "true")
                .build()
            val licenseUrl = HttpUrl.Builder()
                .scheme("https")
                .host("huggingface.co")
                .addPathSegment(owner)
                .addPathSegment(repo)
                .build()
                .toString()

            val reqBuilder = Request.Builder().url(apiUrl).get()
            safeBearerHeader(bearerToken)?.let { reqBuilder.header("Authorization", it) }

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 401) {
                    return@withContext HubApiResult.NetworkError(
                        "Authentication required (HTTP 401) for $cleanRepo. Sign in or check your Hugging Face token."
                    )
                }
                if (resp.code == 403) {
                    return@withContext HubApiResult.GatedRepoError(
                        repoId = cleanRepo,
                        licenseUrl = licenseUrl
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext HubApiResult.NetworkError("HTTP ${resp.code} loading $cleanRepo")
                }
                val body = readBodyLimited(resp.body).ifBlank { "[]" }
                val files = parseRepoTreeJson(cleanRepo, body)
                HubApiResult.Success(files)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            // H17: Surface actual error instead of silently returning stale sha256=null curated entry.
            HubApiResult.NetworkError(e.message ?: "Failed to load repository files for $cleanRepo")
        }
    }

    fun parseModelsJsonArray(jsonStr: String, isTaskSpeechTab: Boolean): List<HubRepoItem> {
        val arr = JSONArray(jsonStr)
        val out = mutableListOf<HubRepoItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optStringOrNull("id") ?: obj.optStringOrNull("modelId") ?: continue
            if (parseOwnerRepo(id) == null) continue
            val downloads = obj.optLong("downloads", 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val likes = obj.optLong("likes", 0L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
            val gatedVal = obj.opt("gated")
            val isGated = gatedVal == true ||
                (gatedVal is String && !gatedVal.equals("false", ignoreCase = true) && gatedVal.isNotBlank())
            val author = id.substringBefore("/", "community")
            val shortName = id.substringAfter("/", id)
            // H27: Only classify as TASK/SPEECH when repo name/author indicates Cactus models.
            val looksCactus = id.contains("cactus", ignoreCase = true) ||
                id.contains("needle", ignoreCase = true) ||
                id.contains("whistle", ignoreCase = true)
            val slot = when {
                id.contains("whistle", ignoreCase = true) && (isTaskSpeechTab || looksCactus) -> ModelRoleSlot.SPEECH
                looksCactus && id.contains("needle", ignoreCase = true) -> ModelRoleSlot.TASK
                isTaskSpeechTab && looksCactus -> ModelRoleSlot.TASK
                else -> ModelRoleSlot.REPLY
            }
            out.add(
                HubRepoItem(
                    repoId = id,
                    displayName = shortName,
                    author = author,
                    downloads = downloads,
                    likes = likes,
                    isGated = isGated,
                    roleSlot = slot,
                    summary = if (slot == ModelRoleSlot.REPLY) {
                        "GGUF model repository by $author"
                    } else {
                        "Cactus .cact model repository by $author"
                    }
                )
            )
        }
        return out.distinctBy { it.repoId }
    }

    fun parseRepoTreeJson(repoId: String, jsonStr: String): List<HubModelFile> {
        val cleanRepo = parseOwnerRepo(repoId) ?: return emptyList()
        val (owner, repo) = cleanRepo.split("/", limit = 2)
        val arr = JSONArray(jsonStr)
        val out = mutableListOf<HubModelFile>()
        val splitRegex = Regex(""".*-(\d{5})-of-(\d{5})\.gguf$""", RegexOption.IGNORE_CASE)

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            // H28: Skip directories whose names happen to end in .gguf/.cact.
            if (obj.optStringOrNull("type")?.let { !it.equals("file", ignoreCase = true) } == true) {
                continue
            }
            val path = obj.optStringOrNull("path") ?: continue
            if (!path.endsWith(".gguf", ignoreCase = true) &&
                !path.endsWith(".cact", ignoreCase = true)
            ) {
                continue
            }
            val segments = path.split("/")
            if (segments.any { it.isBlank() || it == "." || it == ".." || it.contains('\\') }) {
                continue
            }

            val lfs = obj.optJSONObject("lfs")
            val size = (lfs?.optLong("size", 0L) ?: obj.optLong("size", 0L)).coerceAtLeast(0L)
            // H9: Reject literal "null" and non-SHA-256 strings.
            val sha256 = lfs?.optStringOrNull("oid")
                ?.lowercase(Locale.ROOT)
                ?.takeIf { SHA256_RE.matches(it) }
            val match = splitRegex.matchEntire(path)
            val splitIdx = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            val splitTot = match?.groupValues?.getOrNull(2)?.toIntOrNull()

            // H12: Properly encode each path segment via HttpUrl.
            val urlBuilder = HttpUrl.Builder()
                .scheme("https")
                .host("huggingface.co")
                .addPathSegment(owner)
                .addPathSegment(repo)
                .addPathSegment("resolve")
                .addPathSegment("main")
            for (seg in segments) urlBuilder.addPathSegment(seg)

            out.add(
                HubModelFile(
                    fileName = path,
                    sizeBytes = size,
                    sha256 = sha256,
                    quantization = ModelMetadataInspector.inferQuantizationFromName(path),
                    downloadUrl = urlBuilder.build().toString(),
                    splitIndex = splitIdx,
                    splitTotal = splitTot
                )
            )
        }

        // H19: Prefer standalone non-split files; exclude mmproj/imatrix helpers.
        val noHelpers = out.filterNot {
            it.fileName.contains("mmproj", ignoreCase = true) ||
                it.fileName.contains("imatrix", ignoreCase = true)
        }.ifEmpty { out }
        val mainFiles = noHelpers.filterNot {
            it.splitTotal != null && it.splitTotal > 1
        }.ifEmpty { emptyList() }

        fun quantRank(q: String): Int = when (q.uppercase(Locale.ROOT)) {
            "Q4_K_M" -> 0
            "Q4_K_S" -> 1
            "IQ4_XS" -> 2
            "Q4_0" -> 3
            "Q5_K_M" -> 4
            "Q5_K_S" -> 5
            "Q6_K" -> 6
            "Q8_0" -> 7
            "CQ2 (CACTUS)", "CQ2", "CQ4" -> 0
            "F16", "BF16" -> 20
            else -> 10
        }

        return mainFiles.sortedWith(compareBy({ quantRank(it.quantization) }, { it.sizeBytes }))
    }

    private fun JSONObject.optStringOrNull(key: String): String? {
        if (!has(key) || isNull(key)) return null
        val v = optString(key, "").trim()
        return v.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val REDIRECT_URI = "com.sky.assistant://oauth-callback"
        private const val MAX_JSON_BYTES = 4 * 1024 * 1024
        private val SHA256_RE = Regex("^[0-9a-f]{64}$")
        private val REPO_SEGMENT_RE = Regex("^[A-Za-z0-9._-]+$")

        /**
         * H1 + H26: Strictly validates and normalizes a Hugging Face repo ID or URL into
         * `"owner/repo"`, rejecting path traversal, queries, fragments, and invalid hosts.
         */
        fun parseOwnerRepo(input: String): String? {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return null

            val pathPart = if (trimmed.contains("://")) {
                val parsed = trimmed.toHttpUrlOrNull() ?: return null
                val host = parsed.host.lowercase(Locale.ROOT)
                if (host != "huggingface.co" && host != "www.huggingface.co" && host != "hf.co") {
                    return null
                }
                parsed.encodedPath.trimStart('/')
            } else {
                val stripped = trimmed
                    .removePrefix("www.huggingface.co/")
                    .removePrefix("huggingface.co/")
                    .removePrefix("hf.co/")
                if (stripped.contains('?') || stripped.contains('#')) return null
                stripped.trimStart('/')
            }

            val segments = pathPart.split('/').filter { it.isNotEmpty() }
            if (segments.size < 2) return null
            val owner = segments[0]
            val repo = segments[1].removeSuffix(".git")
            if (owner == "." || owner == ".." || repo == "." || repo == "..") return null
            if (!REPO_SEGMENT_RE.matches(owner) || !REPO_SEGMENT_RE.matches(repo)) return null
            return "$owner/$repo"
        }
    }
}
